/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.feature.vehicleTracking.domain.CellIndexer
import com.mozgobolt.feature.vehicleTracking.domain.EARTH_RADIUS_KM
import com.mozgobolt.feature.vehicleTracking.domain.LIVE_VEHICLE_ALIAS_WINDOW_SECONDS
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import com.mozgobolt.feature.vehicleTracking.domain.NearbyLocationFeed
import com.mozgobolt.feature.vehicleTracking.domain.NoOpVehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.SphericalPoint
import com.mozgobolt.feature.vehicleTracking.domain.buyerVisiblePoint
import com.mozgobolt.feature.vehicleTracking.domain.haversineKm
import com.mozgobolt.feature.vehicleTracking.domain.model.ActiveVehicleLocationAssignmentSnapshot
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEvent
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEventBatch
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationStateSnapshot
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.domain.snapToCellCenter
import com.mozgobolt.feature.vehicleTracking.routing.dto.request.MAX_TELEMETRY_POINTS_PER_REQUEST
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.math.cos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val TEST_AWAIT_TIMEOUT = 2.seconds

private suspend fun <T> Flow<T>.firstWithTimeout(): T = withTimeout(TEST_AWAIT_TIMEOUT) { first() }

// Let the asynchronous test collector start and register its single nearby subscription.
private const val COLLECTOR_ATTACHMENT_YIELDS = 1

private suspend fun awaitAllCollectorsAttached() {
    repeat(COLLECTOR_ATTACHMENT_YIELDS) { yield() }
}

private fun pointAtEastwardDistance(
    center: GeoPoint,
    distanceKm: Double,
): GeoPoint {
    val longitudeOffset =
        Math.toDegrees(
            distanceKm / (EARTH_RADIUS_KM * cos(Math.toRadians(center.latitude))),
        )
    return GeoPoint(center.latitude, center.longitude + longitudeOffset)
}

private fun VehicleLiveEvent.expectPosition(): VehicleLocationUpdate =
    when (this) {
        is VehicleLiveEvent.Position -> update
        is VehicleLiveEvent.Offline -> error("expected a Position event but got Offline(vehicleId=$vehicleId)")
        VehicleLiveEvent.ResyncRequired -> error("expected a Position event but got ResyncRequired")
    }

class InMemoryVehicleLocationHubTest {
    private val baseRecordedAt = Instant.now().minusSeconds(30)

    // Deterministic, geography-free stand-in: buckets whole-degree lat/lon into a cell, and
    // treats radiusKm as "how many whole-degree buckets to reach in each direction." Real
    // geospatial correctness (k-ring coverage, boundary handling) is H3CellIndexerTest's job —
    // this hub's own tests only need *some* partitioning scheme to exercise cell-scoped vs.
    // nearby subscription/snapshot behavior.
    private class FakeCellIndexer : CellIndexer {
        override fun cellFor(
            latitude: Double,
            longitude: Double,
        ): CellId = CellId("${latitude.toInt()}:${longitude.toInt()}")

        override fun cellsWithin(
            latitude: Double,
            longitude: Double,
            radiusKm: Double,
        ): Set<CellId> {
            val reach = radiusKm.toInt().coerceAtLeast(1)
            val baseLat = latitude.toInt()
            val baseLon = longitude.toInt()
            return buildSet {
                for (deltaLat in -reach..reach) {
                    for (deltaLon in -reach..reach) {
                        add(CellId("${baseLat + deltaLat}:${baseLon + deltaLon}"))
                    }
                }
            }
        }

        // Not exercised by this hub's own tests (see the class kdoc) — just needs to agree with
        // cellFor's own bucketing scheme so the interface contract holds.
        override fun centerOf(cellId: CellId): GeoPoint {
            val (lat, lon) = cellId.value.split(":").map { it.toDouble() }
            return GeoPoint(latitude = lat, longitude = lon)
        }
    }

    // Stateless/deterministic, so a fresh instance here always agrees with whichever
    // FakeCellIndexer a given test constructed its own hub with.
    private val cellIndexerForFixtures = FakeCellIndexer()

    @Test
    fun `concurrent 300 vehicle batches coalesce 200 points per vehicle`() =
        runBlocking {
            val registry = SimpleMeterRegistry()
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer(), MicrometerVehicleTrackingMetrics(registry))
            val feeds = List(3) { hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0) }
            val vehicleCount = 300
            val updatesPerVehicle = 200
            val submittedUpdateCount = vehicleCount * updatesPerVehicle
            val updatesByVehicle =
                (1L..vehicleCount.toLong()).map { vehicleId ->
                    (1L..updatesPerVehicle).map { sequence ->
                        update(vehicleId = vehicleId, latitude = 10.0, longitude = 10.0, assignmentId = 10)
                            .copy(
                                recordedAt = baseRecordedAt.plusMillis(sequence),
                                locationSequence = sequence,
                            )
                    }
                }
            val startTogether = CompletableDeferred<Unit>()

            try {
                val publishers =
                    updatesByVehicle.map { updates ->
                        async(Dispatchers.Default) {
                            startTogether.await()
                            updates.chunked(MAX_TELEMETRY_POINTS_PER_REQUEST).flatMap(hub::publishBatchIfCurrent)
                        }
                    }
                startTogether.complete(Unit)
                val acceptedByVehicle = publishers.awaitAll()
                val finalUpdates = updatesByVehicle.map { it.last() }

                assertEquals(updatesByVehicle, acceptedByVehicle)
                assertEquals(finalUpdates, (1L..vehicleCount.toLong()).map(hub::lastKnownLocation))
                feeds.forEach { feed ->
                    val events =
                        withTimeout(10.seconds) {
                            feed
                                .individualEvents()
                                .take(vehicleCount)
                                .toList()
                                .map { it.expectPosition() }
                        }
                    assertEquals(finalUpdates.toSet(), events.toSet())
                }

                assertEquals(
                    submittedUpdateCount.toDouble(),
                    registry.get("mozgobolt.vehicle_tracking.live_map.updates.submitted").counter().count(),
                )
                assertEquals(
                    submittedUpdateCount.toDouble(),
                    registry.get("mozgobolt.vehicle_tracking.live_map.updates.accepted").counter().count(),
                )
                assertEquals(
                    (vehicleCount * feeds.size * 2).toDouble(),
                    registry.get("mozgobolt.vehicle_tracking.live_map.subscriber.candidates").counter().count(),
                    "each nearby connection remains a fan-out candidate per vehicle in each request",
                )
                assertEquals(
                    2L * vehicleCount,
                    registry.get("mozgobolt.vehicle_tracking.live_map.publish").timer().count(),
                )
            } finally {
                feeds.forEach(AutoCloseable::close)
                registry.close()
            }
        }

    @Test
    fun `slow subscriber is asked to resync instead of losing pending offline states at the cap`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val updates =
                (1L..(MAX_PENDING_VEHICLE_STATES_PER_SUBSCRIBER + 1).toLong()).map { vehicleId ->
                    update(vehicleId = vehicleId, latitude = 10.0, longitude = 10.0)
                }
            assertEquals(updates, hub.publishBatchIfCurrent(updates))
            val feed = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)
            assertEquals(updates.size, feed.snapshot.size)

            try {
                updates.forEach { hub.markOffline(it.vehicleId) }
                assertEquals(
                    listOf(VehicleLiveEvent.ResyncRequired),
                    withTimeout(TEST_AWAIT_TIMEOUT) { feed.individualEvents().toList() },
                )
                assertTrue(hub.snapshotNear(10.0, 10.0, 1.0).isEmpty())
                assertEquals(0, hub.indexedNearbyCellCount())
            } finally {
                feed.close()
            }
        }

    private fun update(
        vehicleId: Long,
        latitude: Double,
        longitude: Double,
        assignmentId: Long? = null,
    ) = VehicleLocationUpdate(
        vehicleId = vehicleId,
        vendorUserId = vehicleId,
        latitude = latitude,
        longitude = longitude,
        recordedAt = Instant.now(),
        cellId = cellIndexerForFixtures.cellFor(latitude, longitude),
        assignmentId = assignmentId,
        sharesLocationWithCustomers = true,
    )

    @Test
    fun `subscribeNear receives an update published within the queried area`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val received =
                async { hub.subscribeNear(latitude = 10.0, longitude = 10.0, radiusKm = 1.0).firstWithTimeout() }
            awaitAllCollectorsAttached()

            hub.publish(update(vehicleId = 1, latitude = 10.002, longitude = 10.002))

            assertEquals(1L, received.await().expectPosition().vehicleId)
        }

    @Test
    fun `subscribeNear never receives an update published far outside the queried area`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val nearby =
                async { hub.subscribeNear(latitude = 10.0, longitude = 10.0, radiusKm = 1.0).firstWithTimeout() }
            awaitAllCollectorsAttached()

            hub.publish(update(vehicleId = 99, latitude = 50.0, longitude = 50.0))
            hub.publish(update(vehicleId = 1, latitude = 10.0, longitude = 10.0))

            // If the far-away publish had leaked into this subscription, .first() would have
            // resolved to vehicle 99 instead — proving the partition actually isolates traffic.
            assertEquals(1L, nearby.await().expectPosition().vehicleId)
        }

    @Test
    fun `subscribeNear with no cells covering the query completes immediately, empty`() =
        runBlocking {
            val hub =
                InMemoryVehicleLocationHub(
                    cellIndexer =
                        object : CellIndexer by FakeCellIndexer() {
                            override fun cellsWithin(
                                latitude: Double,
                                longitude: Double,
                                radiusKm: Double,
                            ) = emptySet<CellId>()
                        },
                )

            // emptyFlow() completes immediately without ever emitting — firstOrNull() returns
            // null for that; first() would throw NoSuchElementException instead of hanging. The
            // timeout here is a safety net against a future regression, not the thing under test.
            val result = withTimeout(TEST_AWAIT_TIMEOUT) { hub.subscribeNear(0.0, 0.0, 1.0).firstOrNull() }

            assertNull(result)
        }

    @Test
    fun `snapshotNear includes vehicles within the queried area and excludes those outside it`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        hub.publish(update(vehicleId = 1, latitude = 10.0, longitude = 10.0))
        hub.publish(update(vehicleId = 2, latitude = 50.0, longitude = 50.0))

        val snapshot = hub.snapshotNear(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)

        assertEquals(listOf(1L), snapshot.map { it.vehicleId })
    }

    @Test
    fun `snapshot reconciliation restores current positions and emits offline for ended assignments`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val publicUpdate = update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)
            val startOfReconciliation = System.nanoTime()
            hub.reconcileSnapshot(
                VehicleLocationStateSnapshot(
                    activeAssignments =
                        listOf(
                            ActiveVehicleLocationAssignmentSnapshot(
                                vehicleId = 1,
                                assignmentId = 10,
                                vendorUserId = publicUpdate.vendorUserId,
                                startedAt = publicUpdate.recordedAt.minusSeconds(1),
                                sharesLocationWithCustomers = true,
                            ),
                        ),
                    latestLocations = listOf(publicUpdate),
                ),
                snapshotStartedAtNanos = startOfReconciliation,
            )
            assertEquals(publicUpdate, hub.lastKnownLocation(1))

            val offline =
                async {
                    hub
                        .subscribeNear(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)
                        .firstWithTimeout()
                }
            awaitAllCollectorsAttached()
            hub.reconcileSnapshot(
                VehicleLocationStateSnapshot(activeAssignments = emptyList(), latestLocations = emptyList()),
                snapshotStartedAtNanos = System.nanoTime() + 1,
            )

            assertEquals(VehicleLiveEvent.Offline(vehicleId = 1), offline.await())
            assertNull(hub.lastKnownLocation(1))
        }

    @Test
    fun `snapshot reconciliation removes multiple stale positions without skipping entries`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val updates =
                (1L..3L).map { vehicleId ->
                    update(vehicleId = vehicleId, latitude = 10.0, longitude = 10.0, assignmentId = vehicleId * 10)
                }
            updates.forEach(hub::publish)
            val feed = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)

            try {
                hub.reconcileSnapshot(
                    VehicleLocationStateSnapshot(activeAssignments = emptyList(), latestLocations = emptyList()),
                    snapshotStartedAtNanos = System.nanoTime() + 1,
                )
                val offlineVehicleIds =
                    withTimeout(TEST_AWAIT_TIMEOUT) {
                        feed
                            .individualEvents()
                            .take(updates.size)
                            .toList()
                            .map { event ->
                                when (event) {
                                    is VehicleLiveEvent.Offline -> {
                                        event.vehicleId
                                    }

                                    is VehicleLiveEvent.Position -> {
                                        error("reconciliation must remove stale locations, not reposition them")
                                    }

                                    VehicleLiveEvent.ResyncRequired -> {
                                        error("three stale locations must not overflow the subscriber")
                                    }
                                }
                            }
                    }

                assertEquals(updates.map { it.vehicleId }.toSet(), offlineVehicleIds.toSet())
                assertTrue(hub.snapshotNear(10.0, 10.0, 1.0).isEmpty())
                assertEquals(0, hub.indexedNearbyCellCount())
            } finally {
                feed.close()
            }
        }

    @Test
    fun `snapshot reconciliation cannot overwrite or remove a location received after its read began`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        val newer =
            update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)
                .copy(recordedAt = Instant.now())
        val snapshotStartedAt = System.nanoTime() - 1
        assertTrue(hub.publishIfCurrent(newer))
        val olderSnapshotUpdate = newer.copy(recordedAt = newer.recordedAt.minusSeconds(1))

        hub.reconcileSnapshot(
            VehicleLocationStateSnapshot(
                activeAssignments =
                    listOf(
                        ActiveVehicleLocationAssignmentSnapshot(
                            vehicleId = newer.vehicleId,
                            assignmentId = requireNotNull(newer.assignmentId),
                            vendorUserId = newer.vendorUserId,
                            startedAt = newer.recordedAt.minusSeconds(10),
                            sharesLocationWithCustomers = true,
                        ),
                    ),
                latestLocations = listOf(olderSnapshotUpdate),
            ),
            snapshotStartedAtNanos = snapshotStartedAt,
        )

        assertEquals(newer, hub.lastKnownLocation(1))
    }

    @Test
    fun `an unconsented location remains private to movement validation`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        val privateUpdate =
            update(vehicleId = 1, latitude = 10.0, longitude = 10.0)
                .copy(sharesLocationWithCustomers = false)

        assertTrue(hub.publishIfCurrent(privateUpdate))

        assertTrue(hub.snapshotNear(10.0, 10.0, 1.0).isEmpty())
        assertEquals(privateUpdate, hub.lastKnownLocation(vehicleId = 1))
    }

    @Test
    fun `withdrawing location consent removes the public position and emits offline`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val publicUpdate =
                update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)
                    .copy(locationSequence = 1)
            assertTrue(hub.publishIfCurrent(publicUpdate))

            val offline =
                async { hub.subscribeNear(latitude = 10.0, longitude = 10.0, radiusKm = 1.0).firstWithTimeout() }
            awaitAllCollectorsAttached()
            val privateUpdate = publicUpdate.copy(sharesLocationWithCustomers = false)

            hub.reconcileSnapshot(
                VehicleLocationStateSnapshot(
                    activeAssignments =
                        listOf(
                            ActiveVehicleLocationAssignmentSnapshot(
                                vehicleId = publicUpdate.vehicleId,
                                assignmentId = requireNotNull(publicUpdate.assignmentId),
                                vendorUserId = publicUpdate.vendorUserId,
                                startedAt = publicUpdate.recordedAt.minusSeconds(1),
                                sharesLocationWithCustomers = false,
                            ),
                        ),
                    latestLocations = listOf(privateUpdate),
                ),
                snapshotStartedAtNanos = System.nanoTime(),
            )
            assertFalse(hub.publishIfCurrent(publicUpdate))
            assertFalse(requireNotNull(hub.lastKnownLocation(vehicleId = 1)).sharesLocationWithCustomers)
            assertEquals(VehicleLiveEvent.Offline(vehicleId = 1), offline.await())
            assertEquals(0, hub.indexedPublicVehicleCount())
            assertTrue(hub.snapshotNear(10.0, 10.0, 1.0).isEmpty())
            assertEquals(privateUpdate, hub.lastKnownLocation(1))
        }

    @Test
    fun `a legacy unassigned point cannot resurrect an ended assignment`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        val endedAssignment = update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)
        assertTrue(hub.publishIfCurrent(endedAssignment))
        assertTrue(hub.markOffline(vehicleId = 1, assignmentId = 10))

        assertFalse(
            hub.publishIfCurrent(
                endedAssignment.copy(
                    assignmentId = null,
                    recordedAt = Instant.now().plusSeconds(1),
                ),
            ),
        )
        assertNull(hub.lastKnownLocation(1))
    }

    @Test
    fun `repeated offline signals for the ended assignment are idempotently accepted`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        assertTrue(hub.publishIfCurrent(update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)))

        assertTrue(hub.markOffline(vehicleId = 1, assignmentId = 10))
        assertTrue(hub.markOffline(vehicleId = 1, assignmentId = 10))

        assertNull(hub.lastKnownLocation(1))
    }

    @Test
    fun `stale private location is removed without publishing an offline event`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val privateUpdate =
                update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)
                    .copy(sharesLocationWithCustomers = false)
            assertTrue(hub.publishIfCurrent(privateUpdate))
            val nextPosition =
                async { hub.subscribeNear(latitude = 10.0, longitude = 10.0, radiusKm = 1.0).firstWithTimeout() }
            awaitAllCollectorsAttached()

            hub.sweepStaleLocations(System.nanoTime() + 6 * 60 * 1_000_000_000L)
            hub.publish(update(vehicleId = 2, latitude = 10.0, longitude = 10.0))

            assertEquals(2L, nextPosition.await().expectPosition().vehicleId)
            assertNull(hub.lastKnownLocation(1))
        }

    @Test
    fun `a live location expires and notifies nearby subscribers after five minutes`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val update = update(vehicleId = 1, latitude = 10.0, longitude = 10.0)
            hub.publish(update)
            val offline =
                async { hub.subscribeNear(latitude = 10.0, longitude = 10.0, radiusKm = 1.0).firstWithTimeout() }
            awaitAllCollectorsAttached()

            hub.sweepStaleLocations(System.nanoTime() + 6 * 60 * 1_000_000_000L)

            assertEquals(VehicleLiveEvent.Offline(vehicleId = 1), offline.await())
            assertTrue(hub.snapshotNear(10.0, 10.0, 1.0).isEmpty())
            assertNull(hub.lastKnownLocation(1))
        }

    @Test
    fun `stale sweep removes multiple public locations and emits each offline event`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val vehicleIds = (1L..20L).toSet()
            vehicleIds.forEach { vehicleId ->
                hub.publish(update(vehicleId = vehicleId, latitude = 10.0, longitude = 10.0))
            }
            val feed = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)
            assertEquals(vehicleIds, feed.snapshot.map(VehicleLocationUpdate::vehicleId).toSet())

            hub.sweepStaleLocations(System.nanoTime() + 6 * 60 * 1_000_000_000L)
            val offlineVehicleIds =
                feed
                    .individualEvents()
                    .take(vehicleIds.size)
                    .toList()
                    .map { event ->
                        when (event) {
                            is VehicleLiveEvent.Offline -> event.vehicleId
                            is VehicleLiveEvent.Position -> error("stale locations must be removed, not repositioned")
                            VehicleLiveEvent.ResyncRequired -> error("stale sweep must not request a resync")
                        }
                    }.toSet()
            feed.close()

            assertEquals(vehicleIds, offlineVehicleIds)
            assertTrue(hub.snapshotNear(10.0, 10.0, 1.0).isEmpty())
        }

    @Test
    fun `a later publish for the same vehicle replaces its nearby snapshot position`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        hub.publish(update(vehicleId = 1, latitude = 10.0, longitude = 10.0))
        hub.publish(update(vehicleId = 1, latitude = 10.005, longitude = 10.005))

        val snapshot = hub.snapshotNear(10.0, 10.0, 1.0)
        assertEquals(1, snapshot.size)
        assertEquals(10.005, snapshot.single().latitude)
    }

    @Test
    fun `nearby snapshots follow public vehicles across cells and remove private or offline vehicles`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        hub.publish(update(vehicleId = 1, latitude = 10.0, longitude = 10.0))
        hub.publish(update(vehicleId = 2, latitude = 10.0, longitude = 10.0))
        hub.publish(update(vehicleId = 1, latitude = 50.0, longitude = 50.0))

        assertEquals(listOf(2L), hub.snapshotNear(10.0, 10.0, 1.0).map { it.vehicleId })
        assertEquals(listOf(1L), hub.snapshotNear(50.0, 50.0, 1.0).map { it.vehicleId })

        hub.publish(
            update(vehicleId = 2, latitude = 50.0, longitude = 50.0)
                .copy(sharesLocationWithCustomers = false),
        )
        assertEquals(listOf(1L), hub.snapshotNear(50.0, 50.0, 1.0).map { it.vehicleId })

        hub.markOffline(vehicleId = 1)
        assertTrue(hub.snapshotNear(50.0, 50.0, 1.0).isEmpty())
    }

    @Test
    fun `publishing with no subscriber anywhere near is a no-op, not an error`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())

        hub.publish(update(vehicleId = 1, latitude = 10.0, longitude = 10.0))
        // No assertion beyond "this doesn't throw" — nobody has subscribed to this cell yet, so
        // there's no flow to emit into and nothing to observe.

        assertTrue(hub.snapshotNear(10.0, 10.0, 1.0).isNotEmpty())
    }

    @Test
    fun `lastKnownLocation is null for a vehicle that has never published`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())

        assertNull(hub.lastKnownLocation(vehicleId = 999))
    }

    @Test
    fun `lastKnownLocation reflects the most recent publish for that vehicle only`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        hub.publish(update(vehicleId = 1, latitude = 10.0, longitude = 10.0))
        hub.publish(update(vehicleId = 2, latitude = 20.0, longitude = 20.0))
        hub.publish(update(vehicleId = 1, latitude = 10.5, longitude = 10.5))

        assertEquals(10.5, hub.lastKnownLocation(vehicleId = 1)?.latitude)
        assertEquals(20.0, hub.lastKnownLocation(vehicleId = 2)?.latitude)
    }

    @Test
    fun `snapshot excludes H3 candidate cells whose points are outside the requested radius`() {
        val indexer = H3CellIndexer()
        val latitude = 47.4979
        val longitude = 19.0402
        val outsideLongitude = longitude + 0.1
        val outsideCell = indexer.cellFor(latitude, outsideLongitude)
        assertTrue(outsideCell in indexer.cellsWithin(latitude, longitude, radiusKm = 5.0))

        val hub = InMemoryVehicleLocationHub(indexer)
        hub.publish(
            VehicleLocationUpdate(
                vehicleId = 1,
                vendorUserId = 1,
                latitude = latitude,
                longitude = outsideLongitude,
                recordedAt = Instant.now(),
                cellId = outsideCell,
                sharesLocationWithCustomers = true,
            ),
        )

        assertTrue(hub.snapshotNear(latitude, longitude, radiusKm = 5.0).isEmpty())
    }

    @Test
    fun `live subscription reports a vehicle leaving the exact radius as offline`() =
        runBlocking {
            val indexer = H3CellIndexer()
            val center = indexer.snapToCellCenter(47.87401, 20.379238)
            val inside = pointAtEastwardDistance(center, 4.90)
            val outside = pointAtEastwardDistance(center, 5.10)
            assertTrue(haversineKm(center.latitude, center.longitude, inside.latitude, inside.longitude) < 5.0)
            assertTrue(haversineKm(center.latitude, center.longitude, outside.latitude, outside.longitude) > 5.0)
            val hub = InMemoryVehicleLocationHub(indexer)
            hub.publish(h3Update(indexer, vehicleId = 1, point = inside, second = 0))

            val observed =
                async { hub.subscribeNear(center.latitude, center.longitude, radiusKm = 5.0).firstWithTimeout() }
            awaitAllCollectorsAttached()
            hub.publish(h3Update(indexer, vehicleId = 1, point = outside, second = 1))

            assertEquals(VehicleLiveEvent.Offline(vehicleId = 1), observed.await())
        }

    @Test
    fun `a stalled radius-boundary subscriber converges to the latest state`() =
        runBlocking {
            val indexer = H3CellIndexer()
            val center = indexer.snapToCellCenter(47.87401, 20.379238)
            val inside = pointAtEastwardDistance(center, 4.90)
            val outside = pointAtEastwardDistance(center, 5.10)
            val hub = InMemoryVehicleLocationHub(indexer)
            hub.publish(h3Update(indexer, vehicleId = 1, point = inside, second = 0))
            val feed = hub.openNearby(center.latitude, center.longitude, radiusKm = 5.0)
            assertEquals(listOf(1L), feed.snapshot.map(VehicleLocationUpdate::vehicleId))

            hub.publish(h3Update(indexer, vehicleId = 1, point = outside, second = 1))
            hub.publish(h3Update(indexer, vehicleId = 1, point = inside, second = 2))

            val latest = feed.individualEvents().firstWithTimeout().expectPosition()
            assertEquals(
                buyerVisiblePoint(inside.latitude, inside.longitude),
                GeoPoint(latest.latitude, latest.longitude),
            )
            feed.close()
        }

    private fun h3Update(
        indexer: H3CellIndexer,
        vehicleId: Long,
        point: GeoPoint,
        second: Long,
    ) = VehicleLocationUpdate(
        vehicleId = vehicleId,
        vendorUserId = vehicleId,
        latitude = point.latitude,
        longitude = point.longitude,
        recordedAt = baseRecordedAt.plusSeconds(second),
        cellId = indexer.cellFor(point.latitude, point.longitude),
        sharesLocationWithCustomers = true,
    )

    @Test
    fun `markOffline removes the vehicle from nearby snapshots`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        hub.publish(update(vehicleId = 1, latitude = 10.0, longitude = 10.0))
        hub.publish(update(vehicleId = 2, latitude = 20.0, longitude = 20.0))

        hub.markOffline(vehicleId = 1)

        assertEquals(listOf(2L), hub.snapshotNear(20.0, 20.0, 1.0).map { it.vehicleId })
        assertTrue(hub.snapshotNear(10.0, 10.0, 1.0).isEmpty())
        assertNull(hub.lastKnownLocation(vehicleId = 1))
    }

    @Test
    fun `an unscoped offline signal cannot end an assigned shift`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        val currentAssignment =
            update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)
                .copy(locationSequence = 1)
        assertTrue(hub.publishIfCurrent(currentAssignment))

        hub.markOffline(vehicleId = 1)

        assertEquals(currentAssignment, hub.lastKnownLocation(vehicleId = 1))
        assertTrue(hub.publishIfCurrent(currentAssignment.copy(locationSequence = 2)))
    }

    @Test
    fun `late points and offline signals from an ended assignment cannot affect a newer shift`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        val oldAssignment = update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)
        val newAssignment = update(vehicleId = 1, latitude = 20.0, longitude = 20.0, assignmentId = 11)

        assertTrue(hub.publishIfCurrent(oldAssignment))
        assertTrue(hub.markOffline(vehicleId = 1, assignmentId = 10))
        assertNull(hub.lastKnownLocation(vehicleId = 1))

        assertTrue(hub.publishIfCurrent(newAssignment))
        assertFalse(
            hub.publishIfCurrent(
                oldAssignment.copy(recordedAt = Instant.now().plusSeconds(1)),
            ),
        )
        assertFalse(hub.markOffline(vehicleId = 1, assignmentId = 10))

        assertEquals(newAssignment, hub.lastKnownLocation(vehicleId = 1))
    }

    @Test
    fun `assignment sequence wins when device timestamps tie or move backward`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        val first =
            update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)
                .copy(locationSequence = 1)
        val second =
            first.copy(
                latitude = 10.001,
                recordedAt = first.recordedAt.minusSeconds(60),
                locationSequence = 2,
            )

        assertTrue(hub.publishIfCurrent(first))
        assertTrue(hub.publishIfCurrent(second))
        assertEquals(second, hub.lastKnownLocation(vehicleId = 1))
        assertFalse(hub.publishIfCurrent(first.copy(recordedAt = Instant.now().plusSeconds(1))))
        assertEquals(second, hub.lastKnownLocation(vehicleId = 1))
    }

    @Test
    fun `ended-assignment fences survive stale-location cleanup`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        val oldAssignment = update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)

        assertTrue(hub.publishIfCurrent(oldAssignment))
        assertTrue(hub.markOffline(vehicleId = 1, assignmentId = 10))
        assertFalse(hub.publishIfCurrent(oldAssignment))

        hub.sweepStaleLocations(System.nanoTime() + 6 * 60 * 1_000_000_000L)

        assertFalse(hub.publishIfCurrent(oldAssignment.copy(recordedAt = Instant.now().plusSeconds(1))))
    }

    @Test
    fun `active assignment sequence fence rejects a delayed replay after stale cleanup`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        val staleUpdate =
            update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)
                .copy(sharesLocationWithCustomers = true, locationSequence = 5)

        assertTrue(hub.publishIfCurrent(staleUpdate))
        hub.sweepStaleLocations(System.nanoTime() + LIVE_LOCATION_STALE_AFTER_NANOS + 1)
        assertNull(hub.lastKnownLocation(vehicleId = 1))

        assertFalse(
            hub.publishIfCurrent(
                staleUpdate.copy(recordedAt = Instant.now().plusSeconds(1)),
            ),
        )
        assertNull(hub.lastKnownLocation(vehicleId = 1))

        val nextUpdate = staleUpdate.copy(locationSequence = 6)
        assertTrue(hub.publishIfCurrent(nextUpdate))
        assertEquals(nextUpdate, hub.lastKnownLocation(vehicleId = 1))
    }

    @Test
    fun `snapshot removes an old public point but keeps the active assignment sequence fence`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        val staleUpdate =
            update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)
                .copy(sharesLocationWithCustomers = true, locationSequence = 5)

        assertTrue(hub.publishIfCurrent(staleUpdate))
        hub.reconcileSnapshot(
            VehicleLocationStateSnapshot(
                activeAssignments =
                    listOf(
                        ActiveVehicleLocationAssignmentSnapshot(
                            vehicleId = staleUpdate.vehicleId,
                            assignmentId = requireNotNull(staleUpdate.assignmentId),
                            vendorUserId = staleUpdate.vendorUserId,
                            startedAt = staleUpdate.recordedAt.minusSeconds(1),
                            sharesLocationWithCustomers = true,
                            lastLocationSequence = 5,
                        ),
                    ),
                latestLocations = emptyList(),
            ),
            snapshotStartedAtNanos = System.nanoTime() + 1,
        )

        assertNull(hub.lastKnownLocation(vehicleId = staleUpdate.vehicleId))
        assertEquals(0, hub.indexedPublicVehicleCount())
        assertFalse(hub.publishIfCurrent(staleUpdate))

        val nextUpdate = staleUpdate.copy(locationSequence = 6)
        assertTrue(hub.publishIfCurrent(nextUpdate))
        assertEquals(nextUpdate, hub.lastKnownLocation(vehicleId = staleUpdate.vehicleId))
    }

    @Test
    fun `snapshot removes a mismatched vendor point without ending its active assignment`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        val mismatchedUpdate =
            update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)
                .copy(locationSequence = 5)

        assertTrue(hub.publishIfCurrent(mismatchedUpdate))
        hub.reconcileSnapshot(
            VehicleLocationStateSnapshot(
                activeAssignments =
                    listOf(
                        ActiveVehicleLocationAssignmentSnapshot(
                            vehicleId = mismatchedUpdate.vehicleId,
                            assignmentId = requireNotNull(mismatchedUpdate.assignmentId),
                            vendorUserId = 2,
                            startedAt = mismatchedUpdate.recordedAt.minusSeconds(1),
                            sharesLocationWithCustomers = true,
                            lastLocationSequence = 5,
                        ),
                    ),
                latestLocations = emptyList(),
            ),
            snapshotStartedAtNanos = System.nanoTime() + 1,
        )

        assertNull(hub.lastKnownLocation(vehicleId = mismatchedUpdate.vehicleId))

        val validUpdate = mismatchedUpdate.copy(vendorUserId = 2, locationSequence = 6)
        assertTrue(hub.publishIfCurrent(validUpdate))
        assertEquals(validUpdate, hub.lastKnownLocation(vehicleId = validUpdate.vehicleId))
    }

    @Test
    fun `reconciliation restores the latest ended assignment fence`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        val oldAssignment = update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)

        hub.reconcileSnapshot(
            VehicleLocationStateSnapshot(
                activeAssignments = emptyList(),
                latestLocations = emptyList(),
                latestAssignmentIdsByVehicle =
                    mapOf(oldAssignment.vehicleId to requireNotNull(oldAssignment.assignmentId)),
            ),
            snapshotStartedAtNanos = System.nanoTime(),
        )

        assertFalse(
            hub.publishIfCurrent(
                oldAssignment.copy(recordedAt = Instant.now().plusSeconds(1)),
            ),
        )
    }

    @Test
    fun `markOffline for a vehicle that never published is a safe no-op`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())

        hub.markOffline(vehicleId = 999)

        assertTrue(hub.snapshotNear(0.0, 0.0, 1.0).isEmpty())
    }

    @Test
    fun `markOffline emits an Offline event to subscribers near the vehicle's last-known cell`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            hub.publish(update(vehicleId = 1, latitude = 10.0, longitude = 10.0))

            val nearReceived =
                async { hub.subscribeNear(latitude = 10.0, longitude = 10.0, radiusKm = 1.0).firstWithTimeout() }
            awaitAllCollectorsAttached()

            hub.markOffline(vehicleId = 1)

            assertEquals(VehicleLiveEvent.Offline(vehicleId = 1), nearReceived.await())
        }

    @Test
    fun `markOffline never reaches a subscriber near an unrelated cell`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            hub.publish(update(vehicleId = 1, latitude = 10.0, longitude = 10.0))

            val farAway =
                async { hub.subscribeNear(latitude = 80.0, longitude = 80.0, radiusKm = 1.0).firstWithTimeout() }
            awaitAllCollectorsAttached()

            hub.markOffline(vehicleId = 1)
            // Prove absence, not just "didn't crash": publish something the far-away subscriber
            // DOES expect, and confirm that's what actually arrives — if the offline event had
            // leaked into this subscription instead, .first() would already have resolved to it.
            hub.publish(update(vehicleId = 2, latitude = 80.0, longitude = 80.0))

            assertEquals(2L, farAway.await().expectPosition().vehicleId)
        }

    @Test
    fun `a nearby subscriber receives updates and releases its cell registrations when closed`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val received =
                async { hub.subscribeNear(latitude = 10.0, longitude = 10.0, radiusKm = 1.0).firstWithTimeout() }
            awaitAllCollectorsAttached()

            assertTrue(hub.indexedNearbyCellCount() > 0)
            hub.publish(update(vehicleId = 1, latitude = 10.0, longitude = 10.0))

            assertEquals(1L, received.await().expectPosition().vehicleId)
            assertEquals(0, hub.indexedNearbyCellCount())
        }

    @Test
    fun `openNearby registers before its event flow is collected`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val feed = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)
            assertTrue(feed.snapshot.isEmpty())
            assertTrue(hub.indexedNearbyCellCount() > 0)

            hub.publish(update(vehicleId = 1, latitude = 10.0, longitude = 10.0))

            val position =
                feed
                    .individualEvents()
                    .firstWithTimeout()
                    .expectPosition()
            assertEquals(1L, position.vehicleId)
            feed.close()
            assertEquals(0, hub.indexedNearbyCellCount())
        }

    @Test
    fun `identical viewports share snapshot state but keep independent live feeds`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val firstFeed = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)
            val firstEvents = Channel<VehicleLiveEventBatch>(Channel.UNLIMITED)
            val firstCollector =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    firstFeed.eventBatches.collect(firstEvents::send)
                }
            val feeds = mutableListOf<AutoCloseable>(firstFeed)
            val firstPosition =
                update(vehicleId = 1, latitude = 10.0, longitude = 10.0)
                    .copy(recordedAt = baseRecordedAt.plusSeconds(1))

            try {
                assertEquals(1, hub.indexedNearbyQueryGroupCount())
                hub.publish(firstPosition)
                assertEquals(
                    VehicleLiveEventBatch.Changes(listOf(VehicleLiveEvent.Position(firstPosition))),
                    withTimeout(TEST_AWAIT_TIMEOUT) { firstEvents.receive() },
                )

                val second = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)
                feeds.add(second)
                assertEquals(listOf(firstPosition), second.snapshot)
                assertEquals(1, hub.indexedNearbyQueryGroupCount())

                val differentViewport = hub.openNearby(latitude = 12.0, longitude = 10.0, radiusKm = 1.0)
                feeds.add(differentViewport)
                assertTrue(differentViewport.snapshot.isEmpty())
                val differentRadius = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 2.0)
                feeds.add(differentRadius)
                assertEquals(3, hub.indexedNearbyQueryGroupCount())

                val latestPosition =
                    firstPosition.copy(
                        recordedAt = baseRecordedAt.plusSeconds(2),
                        idempotencyKey = UUID.randomUUID(),
                    )
                hub.publish(latestPosition)

                assertEquals(
                    VehicleLiveEventBatch.Changes(listOf(VehicleLiveEvent.Position(latestPosition))),
                    withTimeout(TEST_AWAIT_TIMEOUT) { firstEvents.receive() },
                )
                assertEquals(
                    VehicleLiveEventBatch.Changes(listOf(VehicleLiveEvent.Position(latestPosition))),
                    withTimeout(TEST_AWAIT_TIMEOUT) { second.eventBatches.first() },
                )

                differentViewport.close()
                differentRadius.close()
                assertEquals(1, hub.indexedNearbyQueryGroupCount())
                firstFeed.close()
                firstCollector.join()
                assertEquals(0, hub.indexedNearbyQueryGroupCount())
            } finally {
                feeds.forEach(AutoCloseable::close)
                firstCollector.cancelAndJoin()
            }
        }

    @Test
    fun `one slow identical-viewport subscriber resyncs without affecting its peer`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val slowFeed = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)
            val fastFeed = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)
            val fastEvents = Channel<VehicleLiveEventBatch>(Channel.UNLIMITED)
            val fastCollector =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    fastFeed.eventBatches.collect(fastEvents::send)
                }

            try {
                val updates =
                    (1L..(MAX_PENDING_VEHICLE_STATES_PER_SUBSCRIBER + 1).toLong()).map { vehicleId ->
                        update(vehicleId = vehicleId, latitude = 10.0, longitude = 10.0)
                    }
                updates.forEach { update ->
                    hub.publish(update)
                    val receivedBatch = withTimeout(TEST_AWAIT_TIMEOUT) { fastEvents.receive() }
                    val batch = assertIs<VehicleLiveEventBatch.Changes>(receivedBatch)
                    assertEquals(listOf(VehicleLiveEvent.Position(update)), batch.events)
                }

                val resync = withTimeout(TEST_AWAIT_TIMEOUT) { slowFeed.eventBatches.first() }
                assertEquals(VehicleLiveEventBatch.ResyncRequired, resync)
                assertEquals(1, hub.indexedNearbyQueryGroupCount())

                val nextUpdate = update(vehicleId = (updates.size + 1).toLong(), latitude = 10.0, longitude = 10.0)
                hub.publish(nextUpdate)
                val nextBatch = withTimeout(TEST_AWAIT_TIMEOUT) { fastEvents.receive() }
                assertEquals(
                    VehicleLiveEventBatch.Changes(listOf(VehicleLiveEvent.Position(nextUpdate))),
                    nextBatch,
                )
            } finally {
                slowFeed.close()
                fastFeed.close()
                fastCollector.cancelAndJoin()
            }

            assertEquals(0, hub.indexedNearbyQueryGroupCount())
        }

    @Test
    fun `thousands of jittered coordinates in the same H3 res-7 cell collapse into 1 group without resync`() =
        runBlocking {
            assertEquals(4_096, MAX_SUBSCRIBER_GROUPS)
            val indexer = H3CellIndexer()
            val cellCenter = indexer.snapToCellCenter(47.4979, 19.0402)
            val hub = InMemoryVehicleLocationHub(indexer)
            val feeds = mutableListOf<NearbyLocationFeed>()

            try {
                repeat(MAX_SUBSCRIBER_GROUPS + 904) { idx ->
                    val jitterLat = cellCenter.latitude + ((idx % 100) - 50) * 1e-6
                    val jitterLon = cellCenter.longitude + ((idx / 100) - 25) * 1e-6
                    feeds += hub.openNearby(jitterLat, jitterLon, 5.0)
                }

                assertEquals(1, hub.indexedNearbyQueryGroupCount())
                val update = h3Update(indexer, vehicleId = 42L, point = cellCenter, second = 1L)
                assertTrue(hub.publishIfCurrent(update))
                val firstBatch = withTimeout(TEST_AWAIT_TIMEOUT) { feeds.first().eventBatches.first() }
                val lastBatch = withTimeout(TEST_AWAIT_TIMEOUT) { feeds.last().eventBatches.first() }
                assertIs<VehicleLiveEventBatch.Changes>(firstBatch)
                assertIs<VehicleLiveEventBatch.Changes>(lastBatch)
            } finally {
                feeds.forEach(AutoCloseable::close)
            }

            assertEquals(0, hub.indexedNearbyQueryGroupCount())
        }

    @Test
    fun `NearbySubscriberRegistry canonically snaps direct non-HTTP callers to cell center`() =
        runBlocking {
            val indexer = H3CellIndexer()
            val cellCenter = indexer.snapToCellCenter(47.4979, 19.0402)
            val stateLock = Any()
            val registry = NearbySubscriberRegistry(stateLock, indexer, NoOpVehicleTrackingMetrics)
            val feedA =
                synchronized(stateLock) {
                    registry.openLocked(
                        snapshotProvider = { snapped ->
                            assertEquals(cellCenter, snapped)
                            emptyList()
                        },
                        latitude = cellCenter.latitude + 0.0001,
                        longitude = cellCenter.longitude - 0.0001,
                        radiusKm = 5.0,
                    )
                }
            val feedB =
                synchronized(stateLock) {
                    registry.openLocked(
                        snapshotProvider = { error("second jittered caller must reuse the snapped group") },
                        latitude = cellCenter.latitude - 0.0001,
                        longitude = cellCenter.longitude + 0.0001,
                        radiusKm = 5.0,
                    )
                }

            try {
                assertEquals(1, registry.indexedQueryGroupCount())
                val vehiclePoint = pointAtEastwardDistance(cellCenter, 4.90)
                val update = h3Update(indexer, vehicleId = 7L, point = vehiclePoint, second = 1L)
                synchronized(stateLock) {
                    registry.publishPositionLocked(
                        update = update,
                        previousCell = null,
                        point = SphericalPoint.fromDegrees(vehiclePoint.latitude, vehiclePoint.longitude),
                    )
                }
                val batchA = assertIs<VehicleLiveEventBatch.Changes>(feedA.eventBatches.firstWithTimeout())
                val batchB = assertIs<VehicleLiveEventBatch.Changes>(feedB.eventBatches.firstWithTimeout())
                assertEquals(listOf(VehicleLiveEvent.Position(update)), batchA.events)
                assertEquals(listOf(VehicleLiveEvent.Position(update)), batchB.events)
            } finally {
                feedA.close()
                feedB.close()
            }
            assertEquals(0, registry.indexedQueryGroupCount())
        }

    @Test
    fun `identical viewport snapshots are reused until shared visibility changes`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        val initialPosition =
            update(vehicleId = 1, latitude = 10.0, longitude = 10.0)
                .copy(recordedAt = baseRecordedAt.plusSeconds(1))
        val feeds = mutableListOf<AutoCloseable>()

        try {
            hub.publish(initialPosition)
            val first = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)
            feeds.add(first)
            val second = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)
            feeds.add(second)

            assertSame(first.snapshot, second.snapshot)

            val latestPosition =
                initialPosition.copy(
                    recordedAt = initialPosition.recordedAt.plusSeconds(1),
                    idempotencyKey = UUID.randomUUID(),
                )
            hub.publish(latestPosition)
            val updated = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)
            feeds.add(updated)

            assertNotSame(first.snapshot, updated.snapshot)
            assertEquals(listOf(initialPosition), first.snapshot)
            assertEquals(listOf(latestPosition), updated.snapshot)

            hub.markOffline(vehicleId = 1)
            val offline = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)
            feeds.add(offline)

            assertNotSame(updated.snapshot, offline.snapshot)
            assertTrue(offline.snapshot.isEmpty())
            assertEquals(listOf(latestPosition), updated.snapshot)
        } finally {
            feeds.forEach(AutoCloseable::close)
        }
    }

    @Test
    fun `nearby feed batches pending latest changes without losing offline state`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val feed = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)
            val firstVehiclePosition =
                update(vehicleId = 1, latitude = 10.0, longitude = 10.0)
                    .copy(recordedAt = baseRecordedAt.plusSeconds(1))
            val secondVehiclePosition =
                update(vehicleId = 2, latitude = 10.0, longitude = 10.0)
                    .copy(recordedAt = baseRecordedAt.plusSeconds(1))
            val latestFirstVehiclePosition =
                firstVehiclePosition.copy(
                    recordedAt = baseRecordedAt.plusSeconds(2),
                    idempotencyKey = UUID.randomUUID(),
                )

            try {
                hub.publish(firstVehiclePosition)
                hub.publish(secondVehiclePosition)
                hub.publish(latestFirstVehiclePosition)
                hub.markOffline(secondVehiclePosition.vehicleId)

                val batch = assertIs<VehicleLiveEventBatch.Changes>(feed.eventBatches.firstWithTimeout())
                assertEquals(
                    listOf(
                        VehicleLiveEvent.Position(latestFirstVehiclePosition),
                        VehicleLiveEvent.Offline(secondVehiclePosition.vehicleId),
                    ),
                    batch.events,
                )
            } finally {
                feed.close()
            }
        }

    @Test
    fun `a relayed copy of a snapshot position is not emitted twice`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            val snapshotPosition = update(vehicleId = 1, latitude = 10.0, longitude = 10.0)
            hub.publish(snapshotPosition)
            val feed = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)

            try {
                val nextBatch =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        feed.eventBatches.first()
                    }

                hub.publish(snapshotPosition)
                yield()
                assertFalse(nextBatch.isCompleted, "the current snapshot already contains this update")

                val nextPosition =
                    snapshotPosition.copy(
                        recordedAt = snapshotPosition.recordedAt.plusSeconds(1),
                        idempotencyKey = UUID.randomUUID(),
                    )
                hub.publish(nextPosition)

                assertEquals(
                    VehicleLiveEventBatch.Changes(listOf(VehicleLiveEvent.Position(nextPosition))),
                    withTimeout(TEST_AWAIT_TIMEOUT) { nextBatch.await() },
                )
            } finally {
                feed.close()
            }
        }

    @Test
    fun `a stalled subscriber still converges, so a vehicle that left is removed however many updates piled up`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
            hub.publish(update(vehicleId = 1, latitude = 10.0, longitude = 10.0))
            val feed = hub.openNearby(latitude = 10.0, longitude = 10.0, radiusKm = 1.0)
            assertEquals(listOf(1L), feed.snapshot.map { it.vehicleId })

            // The consumer is stalled (a slow socket, a starved CPU) while vehicle 1 drives away and
            // far more updates than any fixed buffer holds arrive for vehicle 2.
            hub.publish(update(vehicleId = 1, latitude = 50.0, longitude = 50.0))
            repeat(STALLED_BURST) { hub.publish(update(vehicleId = 2, latitude = 10.0, longitude = 10.0)) }

            val mapAfterStall =
                withTimeout(TEST_AWAIT_TIMEOUT) {
                    feed.individualEvents().take(STALLED_BURST_DISTINCT_VEHICLES).toList()
                }.fold(feed.snapshot.associateBy { it.vehicleId }.keys) { onMap, event ->
                    when (event) {
                        is VehicleLiveEvent.Position -> onMap + event.update.vehicleId
                        is VehicleLiveEvent.Offline -> onMap - event.vehicleId
                        VehicleLiveEvent.ResyncRequired -> error("stalled consumer must not overflow in this test")
                    }
                }
            feed.close()

            assertEquals(setOf(2L), mapAfterStall, "vehicle 1 left, so the stalled consumer must not keep showing it")
        }

    @Test
    fun `sweepExpiredFencesLocked retains recent or active fences and evicts expired inactive ones`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        val baseNanos = 1_000_000_000L
        val oldFence =
            InMemoryVehicleLocationHub.AssignmentFence(
                assignmentId = 10L,
                isEnded = true,
                updatedAtNanos = baseNanos,
                sharesLocationWithCustomers = null,
                lastLocationSequence = 3L,
            )
        val recentFence =
            oldFence.copy(
                assignmentId = 11L,
                updatedAtNanos = baseNanos + ASSIGNMENT_FENCE_RETENTION_NANOS,
            )
        val activeVehicleUpdate = update(vehicleId = 3, latitude = 10.0, longitude = 10.0, assignmentId = 12L)
        hub.publish(activeVehicleUpdate)
        synchronized(hub.stateLock) {
            hub.assignmentFences[1L] = oldFence
            hub.assignmentFences[2L] = recentFence
            hub.assignmentFences[3L] = oldFence.copy(assignmentId = 12L)
            hub.sweepExpiredFencesLocked(baseNanos + ASSIGNMENT_FENCE_RETENTION_NANOS + 1L)
        }

        assertEquals(false, hub.assignmentFences.containsKey(1L))
        assertEquals(true, hub.assignmentFences.containsKey(2L))
        assertEquals(true, hub.assignmentFences.containsKey(3L))
    }

    @Test
    fun `NearbySubscriberRegistry enforces maxSubscriberGroups bound and signals resync`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(H3CellIndexer(), maxSubscriberGroups = 2)
            val feed1 = hub.openNearby(47.50, 19.04, 5.0)
            val feed2 = hub.openNearby(47.60, 19.14, 5.0)
            val overflowFeed = hub.openNearby(47.70, 19.24, 5.0)

            try {
                assertEquals(2, hub.indexedNearbyQueryGroupCount())
                assertEquals(
                    com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEventBatch.ResyncRequired,
                    overflowFeed.eventBatches.first(),
                )
            } finally {
                overflowFeed.close()
                feed1.close()
                feed2.close()
            }
            assertEquals(0, hub.indexedNearbyQueryGroupCount())
        }

    @Test
    fun `resumeAssignment reopens paused assignment fence for higher sequences while rejecting stale replays`() {
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer())
        val first =
            update(vehicleId = 1, latitude = 10.0, longitude = 10.0, assignmentId = 10)
                .copy(locationSequence = 5L)
        assertTrue(hub.publishIfCurrent(first))
        assertTrue(hub.markOffline(vehicleId = 1, assignmentId = 10))
        assertNull(hub.lastKnownLocation(1))

        hub.resumeAssignment(vehicleId = 1, assignmentId = 10)
        assertFalse(hub.publishIfCurrent(first))
        val afterResume = first.copy(locationSequence = 6L, recordedAt = Instant.now())
        assertTrue(hub.publishIfCurrent(afterResume))
        assertEquals(afterResume, hub.lastKnownLocation(1))
    }

    @Test
    fun `resolveActiveVehicleIdByAlias matches current and previous 900s buckets and rejects private or offline`() {
        val fixedNow = Instant.parse("2026-12-25T10:15:00Z")
        val clock = Clock.fixed(fixedNow, ZoneOffset.UTC)
        val hub = InMemoryVehicleLocationHub(FakeCellIndexer(), clock = clock)
        val codec = LiveVehicleAliasCodec.ephemeralFallback()

        val publicUpdate =
            update(vehicleId = 7, latitude = 10.0, longitude = 10.0, assignmentId = 99)
                .copy(recordedAt = fixedNow, receivedAt = fixedNow, sharesLocationWithCustomers = true)
        val privateUpdate =
            update(vehicleId = 8, latitude = 10.0, longitude = 10.0, assignmentId = 100)
                .copy(recordedAt = fixedNow, receivedAt = fixedNow, sharesLocationWithCustomers = false)
        assertTrue(hub.publishIfCurrent(publicUpdate))
        assertTrue(hub.publishIfCurrent(privateUpdate))

        val currentAlias = codec.encode(7L, 99L, fixedNow)
        val prevBucketAlias = codec.encode(7L, 99L, fixedNow.minusSeconds(LIVE_VEHICLE_ALIAS_WINDOW_SECONDS))
        val expiredAlias = codec.encode(7L, 99L, fixedNow.minusSeconds(LIVE_VEHICLE_ALIAS_WINDOW_SECONDS * 2))
        val privateAlias = codec.encode(8L, 100L, fixedNow)

        assertEquals(7L, hub.resolveActiveVehicleIdByAlias(currentAlias, codec))
        assertEquals(7L, hub.resolveActiveVehicleIdByAlias(prevBucketAlias, codec))
        assertNull(hub.resolveActiveVehicleIdByAlias(expiredAlias, codec))
        assertNull(hub.resolveActiveVehicleIdByAlias(privateAlias, codec))

        assertTrue(hub.markOffline(7L, 99L))
        assertNull(hub.resolveActiveVehicleIdByAlias(currentAlias, codec))
    }
}

// Far more events than the old fixed 64-slot subscriber buffer could hold.
private const val STALLED_BURST = 200

// Vehicle 1's latest state and vehicle 2's latest state: all a converging consumer needs to receive.
private const val STALLED_BURST_DISTINCT_VEHICLES = 2
