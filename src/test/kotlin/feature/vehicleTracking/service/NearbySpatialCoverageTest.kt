/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.feature.vehicleTracking.domain.CellIndexer
import com.mozgobolt.feature.vehicleTracking.domain.EARTH_RADIUS_KM
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEvent
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.cos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class NearbySpatialCoverageTest {
    private val h3Indexer = H3CellIndexer()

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

    private fun updateAt(
        vehicleId: Long,
        point: GeoPoint,
        sequence: Long = 1L,
    ): VehicleLocationUpdate =
        VehicleLocationUpdate(
            vehicleId = vehicleId,
            vendorUserId = 100L + vehicleId,
            assignmentId = 200L + vehicleId,
            latitude = point.latitude,
            longitude = point.longitude,
            cellId = h3Indexer.cellFor(point.latitude, point.longitude),
            recordedAt = Instant.now(),
            locationSequence = sequence,
            idempotencyKey = UUID.randomUUID(),
            sharesLocationWithCustomers = true,
        )

    @Test
    fun `neighboring queries in same bucket reuse cached H3 cover`() {
        val calls = AtomicInteger(0)
        val countingIndexer =
            object : CellIndexer by h3Indexer {
                override fun cellsWithin(
                    latitude: Double,
                    longitude: Double,
                    radiusKm: Double,
                ): Set<CellId> {
                    calls.incrementAndGet()
                    return h3Indexer.cellsWithin(latitude, longitude, radiusKm)
                }
            }
        val cache = NearbySpatialCoverageCache(countingIndexer, maxEntries = 16)

        val first = cache.cellsFor(47.501, 19.041, 2.0)
        val second = cache.cellsFor(47.504, 19.044, 2.0)

        assertEquals(1, calls.get())
        assertEquals(first, second)
    }

    @Test
    fun `bounded cache evicts eldest bucket when capacity is exceeded`() {
        val calls = AtomicInteger(0)
        val countingIndexer =
            object : CellIndexer by h3Indexer {
                override fun cellsWithin(
                    latitude: Double,
                    longitude: Double,
                    radiusKm: Double,
                ): Set<CellId> {
                    calls.incrementAndGet()
                    return h3Indexer.cellsWithin(latitude, longitude, radiusKm)
                }
            }
        val cache = NearbySpatialCoverageCache(countingIndexer, maxEntries = 2)

        cache.cellsFor(47.50, 19.04, 2.0)
        cache.cellsFor(47.60, 19.04, 2.0)
        cache.cellsFor(47.70, 19.04, 2.0)
        cache.cellsFor(47.50, 19.04, 2.0)

        assertEquals(4, calls.get())
    }

    @Test
    fun `neighboring exact centers in same bucket get distinct in-out memberships on real H3`() {
        val hub = InMemoryVehicleLocationHub(h3Indexer)
        val centerA = GeoPoint(47.500, 19.040)
        val centerB = GeoPoint(47.504, 19.044)
        val radiusKm = 2.0

        // Place vehicle 1.9 km east of centerB: inside centerB's 2.0 km radius, outside centerA's.
        val vehiclePoint = pointAtEastwardDistance(centerB, 1.9)
        hub.publish(updateAt(vehicleId = 1L, point = vehiclePoint))

        val snapA = hub.snapshotNear(centerA.latitude, centerA.longitude, radiusKm)
        val snapB = hub.snapshotNear(centerB.latitude, centerB.longitude, radiusKm)

        assertTrue(snapA.isEmpty(), "Vehicle should be outside centerA's exact radius")
        assertEquals(listOf(1L), snapB.map { it.vehicleId })
    }

    @Test
    fun `100 nearby buyers keep their own circle across a bucket boundary and two radius tiers`() {
        val hub = InMemoryVehicleLocationHub(h3Indexer)
        val longitude = 19.045
        val latitude = 47.50
        val eastEdge = pointAtEastwardDistance(GeoPoint(latitude, longitude), 5.0)
        hub.publish(updateAt(vehicleId = 1L, point = eastEdge))

        val feeds =
            (0 until 100).map { buyer ->
                val buyerLongitude = longitude + (buyer - 50) * 0.00001
                val radiusKm = if (buyer % 2 == 0) 5.0 else 10.0
                hub.openNearby(latitude, buyerLongitude, radiusKm)
            }
        try {
            feeds.forEachIndexed { buyer, feed ->
                val expectedInside = buyer % 2 == 1 || buyer > 50
                if (buyer != 50) assertEquals(expectedInside, feed.snapshot.any { it.vehicleId == 1L }, "buyer $buyer")
            }
        } finally {
            feeds.forEach { it.close() }
        }
    }

    @Test
    fun `a recently received fix expires based on when it was recorded and cannot be replayed as live`() =
        runBlocking {
            val now = Instant.parse("2026-01-01T10:00:00Z")
            val hub = InMemoryVehicleLocationHub(h3Indexer, clock = Clock.fixed(now, ZoneOffset.UTC))
            val center = GeoPoint(47.50, 19.04)
            val fix =
                updateAt(
                    vehicleId = 10L,
                    point = center,
                ).copy(recordedAt = now.minusSeconds(240), receivedAt = now)

            assertTrue(hub.publishIfCurrent(fix))
            hub.openNearby(center.latitude, center.longitude, 5.0).use { feed ->
                assertEquals(listOf(fix), feed.snapshot)

                hub.sweepStaleLocations(System.nanoTime() + 61.seconds.inWholeNanoseconds)

                assertEquals(
                    VehicleLiveEvent.Offline(fix.vehicleId),
                    withTimeout(2.seconds) {
                        feed.individualEvents().first()
                    },
                )
                assertFalse(hub.publishIfCurrent(fix.copy(recordedAt = now.minusSeconds(301), locationSequence = 2L)))
                assertTrue(hub.snapshotNear(center.latitude, center.longitude, 5.0).isEmpty())
            }
        }

    @Test
    fun `no false negatives near bucket edge and snapshots agree with live updates`() =
        runBlocking {
            val hub = InMemoryVehicleLocationHub(h3Indexer)
            // Near the +0.0049° edge of the 47.50 / 19.04 bucket.
            val edgeCenter = GeoPoint(47.5049, 19.0449)
            val radiusKm = 2.0

            val insidePoint = pointAtEastwardDistance(edgeCenter, 1.95)
            val outsidePoint = pointAtEastwardDistance(edgeCenter, 2.15)

            hub.publish(updateAt(vehicleId = 10L, point = insidePoint, sequence = 1L))

            val snapshot = hub.snapshotNear(edgeCenter.latitude, edgeCenter.longitude, radiusKm)
            assertEquals(listOf(10L), snapshot.map { it.vehicleId })

            val feed = hub.openNearby(edgeCenter.latitude, edgeCenter.longitude, radiusKm)
            feed.use {
                assertEquals(listOf(10L), it.snapshot.map { loc -> loc.vehicleId })

                // Move vehicle outside exact radius -> live feed emits Offline.
                hub.publish(updateAt(vehicleId = 10L, point = outsidePoint, sequence = 2L))
                val removal = withTimeout(2.seconds) { it.individualEvents().first() }
                assertEquals(VehicleLiveEvent.Offline(10L), removal)
                assertFalse(
                    hub.snapshotNear(edgeCenter.latitude, edgeCenter.longitude, radiusKm).any { loc ->
                        loc.vehicleId ==
                            10L
                    },
                )
            }
        }
}
