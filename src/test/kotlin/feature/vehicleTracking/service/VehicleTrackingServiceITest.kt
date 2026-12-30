/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.feature.compliance.domain.UserRestrictionChecker
import com.mozgobolt.feature.proximityNotification.domain.ProximityAlertService
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertBatch
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleShiftPauseService
import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.TelemetrySequenceReservation
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentPauseInterval
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationRepository
import com.mozgobolt.feature.vehicleTracking.domain.ClaimedOutboxBatch
import com.mozgobolt.feature.vehicleTracking.domain.NoOpVehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.PendingOutboxTimestamps
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryDispatchPlan
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryError
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryPoint
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEvent
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationStateSnapshot
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

class VehicleTrackingServiceITest {
    private val budapest = 47.4979 to 19.0402
    private val debrecen = 47.5316 to 21.6273 // ~180km away — used to trigger an implausible jump

    private fun point(
        latitude: Double,
        longitude: Double,
        recordedAt: Instant,
    ) = TelemetryPoint(latitude, longitude, recordedAt)

    @Test
    fun `a vendor with no active vehicle assignment is rejected before touching the hub or history outbox`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val service = newService(activeAssignment = null, hub = hub, outbox = outbox)
            val (lat, lon) = budapest

            val result = service.ingestTelemetry(vendorUserId = 1, points = listOf(point(lat, lon, Instant.now())))

            result.fold(
                onSuccess = { fail("expected NOT_LINKED_TO_VEHICLE but got success") },
                onError = { assertEquals(TelemetryError.NOT_LINKED_TO_VEHICLE, it) },
            )
            assertTrue(hub.published.isEmpty())
            assertTrue(outbox.enqueued.isEmpty())
        }
    }

    @Test
    fun `a vendor with an active GDPR Art 18 processing restriction is rejected before touching hub or outbox`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val service =
                newService(
                    activeAssignment = activeAssignment(vehicleId = 7),
                    hub = hub,
                    outbox = outbox,
                    userRestrictionChecker = UserRestrictionChecker { userId -> userId == 1L },
                )
            val (lat, lon) = budapest

            val result = service.ingestTelemetry(vendorUserId = 1L, points = listOf(point(lat, lon, Instant.now())))

            assertEquals(AppResult.Error(TelemetryError.PROCESSING_RESTRICTED), result)
            assertTrue(hub.published.isEmpty())
            assertTrue(outbox.enqueued.isEmpty())
        }
    }

    @Test
    fun `telemetry rejected by the assignment heartbeat is not published or persisted`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val proximityAlertService = FakeProximityAlertService()
            val service =
                newService(
                    activeAssignment = activeAssignment(vehicleId = 7),
                    hub = hub,
                    outbox = outbox,
                    vehicleRepository = FakeVehicleRepository(companyIdByVehicleId = mapOf(7L to 42L)),
                    proximityAlertService = proximityAlertService,
                    recordTelemetryResult = false,
                )
            val (latitude, longitude) = budapest

            val result =
                service.ingestTelemetry(
                    vendorUserId = 1,
                    points = listOf(point(latitude, longitude, Instant.now())),
                )

            result.fold(
                onSuccess = { fail("expected NOT_LINKED_TO_VEHICLE but got success") },
                onError = { assertEquals(TelemetryError.NOT_LINKED_TO_VEHICLE, it) },
            )
            assertTrue(hub.published.isEmpty())
            assertTrue(outbox.enqueued.isEmpty())
            assertTrue(proximityAlertService.evaluations.isEmpty())
        }
    }

    @Test
    fun `a plausible point is published to the hub and enqueued for the durable history`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val assignment = activeAssignment(vehicleId = 7)
            val service = newService(activeAssignment = assignment, hub = hub, outbox = outbox)
            val (lat, lon) = budapest

            val result = service.ingestTelemetry(vendorUserId = 1, points = listOf(point(lat, lon, Instant.now())))

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(1, hub.published.size)
            assertEquals(7L, hub.published.single().vehicleId)
            // The retention purge scopes its cutoff to a session's ended_at, not each point's own
            // recordedAt — this only works if every point is actually tagged with the assignment
            // it was recorded during, sourced from the vendor's real active assignment, not
            // re-derived some other way.
            assertEquals(assignment.id, hub.published.single().assignmentId)
            assertEquals(1, outbox.enqueued.size)
            assertEquals(assignment.id, outbox.enqueued.single().assignmentId)
        }
    }

    @Test
    fun `live map receives the final batch point while history retains every accepted point`() {
        runBlocking {
            val cellIndexer = H3CellIndexer()
            val hub = InMemoryVehicleLocationHub(cellIndexer)
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val receivedAt = Instant.now()
            val firstRecordedAt = receivedAt.minusSeconds(30)
            val points =
                listOf(
                    point(47.4979, 19.0402, firstRecordedAt),
                    point(47.4980, 19.0402, firstRecordedAt.plusSeconds(5)),
                    point(47.4981, 19.0402, firstRecordedAt.plusSeconds(10)),
                )
            val service =
                newService(
                    activeAssignment =
                        activeAssignment(
                            vehicleId = 7,
                            startedAt = firstRecordedAt.minusSeconds(1),
                        ),
                    hub = hub,
                    outbox = outbox,
                )
            val feed = hub.openNearby(47.4979, 19.0402, radiusKm = 1.0)

            try {
                service
                    .ingestTelemetry(vendorUserId = 1, points = points)
                    .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

                assertEquals(points, outbox.enqueued.map { TelemetryPoint(it.latitude, it.longitude, it.recordedAt) })
                assertEquals(listOf(1L, 2L, 3L), outbox.enqueued.map(VehicleLocationUpdate::locationSequence))
                val finalEvent =
                    assertIs<VehicleLiveEvent.Position>(
                        withTimeout(2.seconds) {
                            feed
                                .individualEvents()
                                .first()
                        },
                    )
                val expectedLiveUpdate =
                    outbox.enqueued.last().copy(
                        latitude = 47.498,
                        longitude = 19.04,
                        cellId = cellIndexer.cellFor(47.498, 19.04),
                    )
                assertEquals(expectedLiveUpdate, finalEvent.update)
            } finally {
                feed.close()
            }
        }
    }

    @Test
    fun `points recorded before the active assignment started are dropped instead of being misattributed`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val startedAt = Instant.now().minusSeconds(10)
            val service =
                newService(
                    activeAssignment = activeAssignment(vehicleId = 7, startedAt = startedAt),
                    hub = hub,
                    outbox = outbox,
                )
            val (latitude, longitude) = budapest

            val result =
                service.ingestTelemetry(
                    vendorUserId = 1,
                    points =
                        listOf(
                            point(latitude, longitude, startedAt.minusSeconds(1)),
                            point(latitude, longitude, startedAt),
                        ),
                )

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(1, hub.published.size)
            assertEquals(startedAt, hub.published.single().recordedAt)
            assertEquals(listOf(startedAt), outbox.enqueued.map(VehicleLocationUpdate::recordedAt))
        }
    }

    @Test
    fun `history staging is independent of local live-projection acceptance`() {
        runBlocking {
            val hub = FakeVehicleLocationHub(acceptUpdates = false)
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val service = newService(activeAssignment = activeAssignment(vehicleId = 7), hub = hub, outbox = outbox)
            val (latitude, longitude) = budapest

            val result =
                service.ingestTelemetry(
                    vendorUserId = 1,
                    points = listOf(point(latitude, longitude, Instant.now())),
                )

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertTrue(hub.published.isEmpty())
            assertEquals(1, outbox.enqueued.size)
        }
    }

    @Test
    fun `failed durable history staging prevents live publication`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository(failEnqueue = true)
            val service = newService(activeAssignment = activeAssignment(vehicleId = 7), hub = hub, outbox = outbox)
            val (latitude, longitude) = budapest

            assertFailsWith<IllegalStateException> {
                service.ingestTelemetry(
                    vendorUserId = 1,
                    points = listOf(point(latitude, longitude, Instant.now())),
                )
            }

            assertTrue(hub.published.isEmpty())
            assertTrue(outbox.enqueued.isEmpty())
        }
    }

    @Test
    fun `an implausible GPS jump within a batch is dropped, the rest of the batch still lands`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val service = newService(activeAssignment = activeAssignment(vehicleId = 7), hub = hub, outbox = outbox)
            val (fromLat, fromLon) = budapest
            val (jumpLat, jumpLon) = debrecen
            val first = point(fromLat, fromLon, Instant.now())
            // ~180km 5 seconds later than `first` — a physically impossible jump.
            val implausibleJump = point(jumpLat, jumpLon, first.recordedAt.plusSeconds(5))
            val plausibleFollowUp = point(fromLat + 0.001, fromLon, first.recordedAt.plusSeconds(30))

            val result =
                service.ingestTelemetry(vendorUserId = 1, points = listOf(first, implausibleJump, plausibleFollowUp))

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            // Only `first` and `plausibleFollowUp` should have landed — the jump was dropped, not
            // just flagged, and it must not have poisoned the "last known" state used to judge the
            // point after it.
            assertEquals(2, hub.published.size)
            assertEquals(fromLat, hub.published[0].latitude)
            assertEquals(fromLat + 0.001, hub.published[1].latitude)
            assertEquals(2, outbox.enqueued.size)
        }
    }

    @Test
    fun `a plausible point triggers a proximity check for the vehicle's company`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val proximityAlertService = FakeProximityAlertService()
            val registry = SimpleMeterRegistry()
            val metrics = MicrometerVehicleTrackingMetrics(registry)
            val service =
                newService(
                    activeAssignment = activeAssignment(vehicleId = 7),
                    hub = hub,
                    outbox = outbox,
                    vehicleRepository = FakeVehicleRepository(companyIdByVehicleId = mapOf(7L to 42L)),
                    proximityAlertService = proximityAlertService,
                    metrics = metrics,
                )
            val (lat, lon) = budapest

            service
                .ingestTelemetry(vendorUserId = 1, points = listOf(point(lat, lon, Instant.now())))
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertEquals(1, proximityAlertService.evaluations.size)
            val evaluation = proximityAlertService.evaluations.single()
            assertEquals(7L, evaluation.vehicleId)
            assertEquals(1L, evaluation.assignmentId)
            assertEquals(42L, evaluation.companyId)
            assertEquals(1L, evaluation.locationSequence)
            assertEquals(lat, evaluation.latitude)
            assertEquals(lon, evaluation.longitude)
            assertEquals(
                1,
                registry.get("mozgobolt.vehicle_tracking.telemetry.preparation").timer().count(),
            )
            assertEquals(
                1,
                registry.get("mozgobolt.vehicle_tracking.telemetry.post_commit").timer().count(),
            )
            assertEquals(
                1.0,
                registry.get("mozgobolt.vehicle_tracking.telemetry.history.outbox.points.staged").counter().count(),
            )
            assertEquals(
                1,
                registry.get("mozgobolt.vehicle_tracking.telemetry.proximity_alert.evaluation").timer().count(),
            )
        }
    }

    @Test
    fun `a shift without customer sharing consent never emits buyer-facing alerts`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val proximityAlertService = FakeProximityAlertService()
            val assignment =
                activeAssignment(vehicleId = 7)
                    .copy(locationSharingConsentedAt = null)
            val service =
                newService(
                    activeAssignment = assignment,
                    hub = hub,
                    outbox = outbox,
                    vehicleRepository = FakeVehicleRepository(companyIdByVehicleId = mapOf(7L to 42L)),
                    proximityAlertService = proximityAlertService,
                )
            val (latitude, longitude) = budapest

            service
                .ingestTelemetry(vendorUserId = 1, points = listOf(point(latitude, longitude, Instant.now())))
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertEquals(false, hub.published.single().sharesLocationWithCustomers)
            assertTrue(proximityAlertService.evaluations.isEmpty())
        }
    }

    @Test
    fun `a batch of several plausible points triggers exactly one proximity check, not one per point`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val proximityAlertService = FakeProximityAlertService()
            val service =
                newService(
                    activeAssignment = activeAssignment(vehicleId = 7),
                    hub = hub,
                    outbox = outbox,
                    vehicleRepository = FakeVehicleRepository(companyIdByVehicleId = mapOf(7L to 42L)),
                    proximityAlertService = proximityAlertService,
                )
            val (lat, lon) = budapest
            val first = point(lat, lon, Instant.now())
            val second = point(lat + 0.001, lon, first.recordedAt.plusSeconds(30))
            val third = point(lat + 0.002, lon, first.recordedAt.plusSeconds(60))

            service
                .ingestTelemetry(vendorUserId = 1, points = listOf(first, second, third))
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertEquals(
                1,
                proximityAlertService.evaluateBatchCallCount,
                "the candidate-fetching queries inside evaluateBatch must run once per batch, not once per point",
            )
            assertEquals(3, proximityAlertService.evaluations.size, "all three points should still be checked")
            assertEquals(
                listOf(1L, 2L, 3L),
                proximityAlertService.evaluations.map { it.locationSequence },
            )
        }
    }

    @Test
    fun `a dropped implausible point never triggers a proximity check`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val proximityAlertService = FakeProximityAlertService()
            val service =
                newService(
                    activeAssignment = activeAssignment(vehicleId = 7),
                    hub = hub,
                    outbox = outbox,
                    vehicleRepository = FakeVehicleRepository(companyIdByVehicleId = mapOf(7L to 42L)),
                    proximityAlertService = proximityAlertService,
                )
            val (fromLat, fromLon) = budapest
            val (jumpLat, jumpLon) = debrecen
            val first = point(fromLat, fromLon, Instant.now())
            val implausibleJump = point(jumpLat, jumpLon, first.recordedAt.plusSeconds(5))

            service
                .ingestTelemetry(vendorUserId = 1, points = listOf(first, implausibleJump))
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertEquals(1, proximityAlertService.evaluations.size, "only the plausible point should be checked")
        }
    }

    @Test
    fun `a vehicle with no resolvable company never triggers a proximity check`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val proximityAlertService = FakeProximityAlertService()
            // No entry for vehicle 7 — findById returns null, so there is no companyId to check.
            val service =
                newService(
                    activeAssignment = activeAssignment(vehicleId = 7),
                    hub = hub,
                    outbox = outbox,
                    vehicleRepository = FakeVehicleRepository(companyIdByVehicleId = emptyMap()),
                    proximityAlertService = proximityAlertService,
                )
            val (lat, lon) = budapest

            service
                .ingestTelemetry(vendorUserId = 1, points = listOf(point(lat, lon, Instant.now())))
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertTrue(proximityAlertService.evaluations.isEmpty())
        }
    }

    @Test
    fun `clientEventId propagates to idempotencyKey and duplicate clientEventId within a batch is deduplicated`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val t0 = Instant.now().minusSeconds(60)
            val service =
                newService(
                    activeAssignment = activeAssignment(vehicleId = 10, startedAt = t0),
                    hub = hub,
                    outbox = outbox,
                )
            val eventId1 = UUID.randomUUID()
            val eventId2 = UUID.randomUUID()
            val points =
                listOf(
                    TelemetryPoint(
                        budapest.first,
                        budapest.second,
                        t0.plusSeconds(10),
                        clientEventId = eventId1,
                        clientSequence = 1L,
                    ),
                    TelemetryPoint(
                        budapest.first + 0.001,
                        budapest.second,
                        t0.plusSeconds(20),
                        clientEventId = eventId1,
                        clientSequence = 2L,
                    ),
                    TelemetryPoint(
                        budapest.first + 0.002,
                        budapest.second,
                        t0.plusSeconds(30),
                        clientEventId = eventId2,
                        clientSequence = 3L,
                    ),
                )

            val result = service.prepareTelemetry(vendorUserId = 1, sessionFamilyId = "family-1", points = points)

            val plan = assertIs<AppResult.Success<TelemetryDispatchPlan>>(result).data
            assertEquals(2, plan.updates.size)
            assertEquals(eventId1, plan.updates[0].idempotencyKey)
            assertEquals(eventId2, plan.updates[1].idempotencyKey)
            assertEquals(budapest.first, plan.updates[0].latitude)
        }
    }

    @Test
    fun `out-of-order offline batch earlier than hub lastKnownLocation is validated chronologically`() {
        runBlocking {
            val t0 = Instant.now().minusSeconds(610)
            val liveTime = t0.plusSeconds(600)
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val service =
                newService(
                    activeAssignment = activeAssignment(vehicleId = 10, startedAt = t0),
                    hub = hub,
                    outbox = outbox,
                )

            // Live point is ~5 km north of Budapest
            service.ingestTelemetry(
                vendorUserId = 1,
                points = listOf(point(budapest.first + 0.045, budapest.second, liveTime)),
            )

            // Offline batch from 5-6 min earlier: >0.5 km from live point, plus a teleport to Debrecen
            val offline1 = point(budapest.first, budapest.second, t0.plusSeconds(60))
            val offline2 = point(budapest.first + 0.01, budapest.second, t0.plusSeconds(120))
            val teleport = point(debrecen.first, debrecen.second, t0.plusSeconds(125))

            val result =
                service.prepareTelemetry(
                    vendorUserId = 1,
                    sessionFamilyId = "family-1",
                    points = listOf(offline2, teleport, offline1),
                )

            val plan = assertIs<AppResult.Success<TelemetryDispatchPlan>>(result).data
            assertEquals(2, plan.updates.size)
            assertEquals(offline1.recordedAt, plan.updates[0].recordedAt)
            assertEquals(offline2.recordedAt, plan.updates[1].recordedAt)
        }
    }

    @Test
    fun `offline backfill does not regress live map, drops implausible boundary, and skips cross-batch duplicates`() {
        runBlocking {
            val t0 = Instant.now().minusSeconds(610)
            val liveTime = t0.plusSeconds(600)
            val liveEventId = UUID.randomUUID()
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val service =
                newService(
                    activeAssignment = activeAssignment(vehicleId = 10, startedAt = t0),
                    hub = hub,
                    outbox = outbox,
                )

            val livePoint =
                TelemetryPoint(
                    latitude = budapest.first + 0.045,
                    longitude = budapest.second,
                    recordedAt = liveTime,
                    clientEventId = liveEventId,
                )
            service
                .ingestTelemetry(vendorUserId = 1, points = listOf(livePoint))
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            val validHistorical =
                TelemetryPoint(
                    latitude = budapest.first,
                    longitude = budapest.second,
                    recordedAt = t0.plusSeconds(60),
                    clientEventId = UUID.randomUUID(),
                )
            val implausibleBoundary =
                TelemetryPoint(
                    latitude = debrecen.first,
                    longitude = debrecen.second,
                    recordedAt = liveTime.minusSeconds(1),
                    clientEventId = UUID.randomUUID(),
                )
            val duplicateLive =
                TelemetryPoint(
                    latitude = budapest.first + 0.045,
                    longitude = budapest.second,
                    recordedAt = liveTime,
                    clientEventId = liveEventId,
                )

            service
                .ingestTelemetry(
                    vendorUserId = 1,
                    points = listOf(validHistorical, implausibleBoundary, duplicateLive),
                ).fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertEquals(liveTime, hub.lastKnownLocation(10)?.recordedAt)
            assertEquals(2, outbox.enqueued.size)
            assertEquals(listOf(liveEventId, validHistorical.clientEventId), outbox.enqueued.map { it.idempotencyKey })
        }
    }

    @Test
    fun `late fix stays in history without appearing live or triggering proximity alerts`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val proximityAlertService = FakeProximityAlertService()
            val now = Instant.now()
            val service =
                newService(
                    activeAssignment = activeAssignment(vehicleId = 7, startedAt = now.minusSeconds(600)),
                    hub = hub,
                    outbox = outbox,
                    vehicleRepository = FakeVehicleRepository(companyIdByVehicleId = mapOf(7L to 42L)),
                    proximityAlertService = proximityAlertService,
                )
            val oldPoint = point(budapest.first, budapest.second, now.minusSeconds(360))

            service
                .ingestTelemetry(vendorUserId = 1, points = listOf(oldPoint))
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertEquals(1, outbox.enqueued.size, "late old fix must still be staged in durable history")
            assertTrue(hub.published.isEmpty(), "late old fix must not be published as live")
            assertTrue(proximityAlertService.evaluations.isEmpty(), "late old fix must not trigger proximity alerts")
        }
    }

    @Test
    fun `mixed batch stages all plausible points in history but publishes and evaluates only fresh live fixes`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val proximityAlertService = FakeProximityAlertService()
            val now = Instant.now()
            val service =
                newService(
                    activeAssignment = activeAssignment(vehicleId = 7, startedAt = now.minusSeconds(600)),
                    hub = hub,
                    outbox = outbox,
                    vehicleRepository = FakeVehicleRepository(companyIdByVehicleId = mapOf(7L to 42L)),
                    proximityAlertService = proximityAlertService,
                )
            val oldPoint = point(budapest.first, budapest.second, now.minusSeconds(360))
            val freshPoint = point(budapest.first + 0.001, budapest.second + 0.001, now.minusSeconds(30))

            service
                .ingestTelemetry(vendorUserId = 1, points = listOf(oldPoint, freshPoint))
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertEquals(2, outbox.enqueued.size, "both plausible points must be staged in durable history")
            assertEquals(1, hub.published.size, "only the fresh point must be published as live")
            assertEquals(freshPoint.recordedAt, hub.published.single().recordedAt)
            assertEquals(
                1,
                proximityAlertService.evaluations.size,
                "only the fresh point must trigger proximity alerts",
            )
            assertEquals(2L, proximityAlertService.evaluations.single().locationSequence)
        }
    }

    @Test
    fun `telemetry points older than 15m or more than 2m in the future are dropped`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val now = Instant.now()
            val service =
                newService(
                    activeAssignment = activeAssignment(vehicleId = 7, startedAt = now.minusSeconds(3_600)),
                    hub = hub,
                    outbox = outbox,
                )
            val tooOld = point(budapest.first, budapest.second, now.minusSeconds(16 * 60))
            val tooFuture = point(budapest.first, budapest.second, now.plusSeconds(180))
            val valid = point(budapest.first, budapest.second, now.minusSeconds(5))

            service
                .ingestTelemetry(vendorUserId = 1, points = listOf(tooOld, tooFuture, valid))
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertEquals(1, outbox.enqueued.size)
            assertEquals(valid.recordedAt, outbox.enqueued.single().recordedAt)
        }
    }

    @Test
    fun `non-monotonic clientSequence is dropped within and across batches`() {
        runBlocking {
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val now = Instant.now()
            val service =
                newService(
                    activeAssignment = activeAssignment(vehicleId = 7, startedAt = now.minusSeconds(120)),
                    hub = hub,
                    outbox = outbox,
                )
            val seq1 = TelemetryPoint(budapest.first, budapest.second, now.minusSeconds(30), clientSequence = 10L)
            val seqReplayInBatch =
                TelemetryPoint(budapest.first + 0.001, budapest.second, now.minusSeconds(20), clientSequence = 10L)
            val seqNext =
                TelemetryPoint(budapest.first + 0.002, budapest.second, now.minusSeconds(10), clientSequence = 11L)

            service
                .ingestTelemetry(vendorUserId = 1, points = listOf(seq1, seqReplayInBatch, seqNext))
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertEquals(listOf(10L, 11L), outbox.enqueued.map { it.clientSequence })

            val staleCrossBatch =
                TelemetryPoint(budapest.first + 0.003, budapest.second, now.minusSeconds(5), clientSequence = 9L)
            service
                .ingestTelemetry(vendorUserId = 1, points = listOf(staleCrossBatch))
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertEquals(2, outbox.enqueued.size)
        }
    }

    @Test
    fun `plausibility falls back to persisted assignment location when hub cache is empty`() {
        runBlocking {
            val hub = FakeVehicleLocationHub(acceptUpdates = false)
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val now = Instant.now()
            val assignment = activeAssignment(vehicleId = 7, startedAt = now.minusSeconds(600))
            val persistedPrevious =
                VehicleLocationUpdate(
                    vehicleId = 7,
                    vendorUserId = 1,
                    latitude = budapest.first,
                    longitude = budapest.second,
                    recordedAt = now.minusSeconds(10),
                    receivedAt = now.minusSeconds(10),
                    cellId = CellId("cell"),
                    assignmentId = assignment.id,
                    locationSequence = 1L,
                )
            val locationRepository =
                object : VehicleLocationRepository {
                    override suspend fun findLiveStateSnapshot(
                        staleAfter: java.time.Duration,
                    ): VehicleLocationStateSnapshot = error("not exercised")

                    override suspend fun insertAll(updates: List<VehicleLocationUpdate>) = error("not exercised")

                    override suspend fun insertAllForCurrentReferences(updates: List<VehicleLocationUpdate>): Int =
                        error("not exercised")

                    override suspend fun purgeOlderThan(cutoff: Instant): Int = error("not exercised")

                    override suspend fun findLatestForAssignment(assignmentId: Long): VehicleLocationUpdate? =
                        persistedPrevious.takeIf { it.assignmentId == assignmentId }
                }
            val service =
                newService(
                    activeAssignment = assignment,
                    hub = hub,
                    outbox = outbox,
                    locationRepository = locationRepository,
                )

            val teleport = point(debrecen.first, debrecen.second, now)
            service
                .ingestTelemetry(vendorUserId = 1, points = listOf(teleport))
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertTrue(outbox.enqueued.isEmpty(), "DB fallback point must reject the 180 km jump")
        }
    }

    @Test
    fun `null clientSequence between sequenced points does not reset monotonic sequence enforcement`() {
        runBlocking {
            val now = Instant.now()
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val assignment = activeAssignment(vehicleId = 7, startedAt = now.minusSeconds(120))
            val service = newService(activeAssignment = assignment, hub = hub, outbox = outbox)

            val batch =
                listOf(
                    point(47.4979, 19.0402, now.minusSeconds(30)).copy(clientSequence = 10L),
                    point(47.4980, 19.0403, now.minusSeconds(20)).copy(clientSequence = null),
                    point(47.4981, 19.0404, now.minusSeconds(10)).copy(clientSequence = 1L),
                )

            service
                .ingestTelemetry(vendorUserId = 1, points = batch)
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })

            assertEquals(listOf(10L, null), outbox.enqueued.map(VehicleLocationUpdate::clientSequence))
        }
    }

    @Test
    fun `telemetry is dropped when assignment is trackingPaused`() =
        runBlocking {
            val now = Instant.now()
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val pausedAssignment =
                activeAssignment(vehicleId = 7, startedAt = now.minusSeconds(120)).copy(
                    trackingPaused = true,
                    trackingPausedAt = now.minusSeconds(30),
                )
            val service = newService(activeAssignment = pausedAssignment, hub = hub, outbox = outbox)

            val result =
                service.ingestTelemetry(
                    vendorUserId = 1,
                    points = listOf(point(47.4979, 19.0402, now.minusSeconds(5))),
                )

            result.fold(onSuccess = {}, onError = { fail("expected empty accepted batch, not $it") })
            assertEquals(emptyList(), outbox.enqueued)
            assertEquals(emptyList(), hub.published)
        }

    @Test
    fun `telemetry inside closed or open pause intervals or after endedAt is dropped`() =
        runBlocking {
            val now = Instant.now()
            val startedAt = now.minusSeconds(300)
            val pausedAt = now.minusSeconds(200)
            val resumedAt = now.minusSeconds(100)
            val endedAt = now.minusSeconds(10)
            val hub = FakeVehicleLocationHub()
            val outbox = FakeVehicleLocationHistoryOutboxRepository()
            val assignment =
                activeAssignment(vehicleId = 7, startedAt = startedAt).copy(endedAt = endedAt)
            val pauseIntervals =
                listOf(
                    VehicleAssignmentPauseInterval(
                        id = 1L,
                        assignmentId = assignment.id,
                        companyId = 1L,
                        pausedAt = pausedAt,
                        resumedAt = resumedAt,
                    ),
                )
            val service =
                newService(
                    activeAssignment = assignment,
                    hub = hub,
                    outbox = outbox,
                    pauseIntervals = pauseIntervals,
                )

            val beforePause = point(47.4979, 19.0402, pausedAt.minusSeconds(1))
            val atPauseStart = point(47.4980, 19.0403, pausedAt)
            val duringPause = point(47.4981, 19.0404, pausedAt.plusSeconds(30))
            val atPauseEnd = point(47.4982, 19.0405, resumedAt)
            val afterResume = point(47.4983, 19.0406, resumedAt.plusSeconds(1))
            val afterEnd = point(47.4984, 19.0407, endedAt.plusSeconds(1))

            val result =
                service.ingestTelemetry(
                    vendorUserId = 1,
                    points = listOf(beforePause, atPauseStart, duringPause, atPauseEnd, afterResume, afterEnd),
                )

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(
                listOf(beforePause.recordedAt, afterResume.recordedAt),
                outbox.enqueued.map(VehicleLocationUpdate::recordedAt),
            )
            assertEquals(
                listOf(beforePause.recordedAt, afterResume.recordedAt),
                hub.published.map(VehicleLocationUpdate::recordedAt),
            )
        }

    private fun activeAssignment(
        vehicleId: Long,
        startedAt: Instant = Instant.now(),
    ) = VehicleAssignment(
        id = 1,
        vehicleId = vehicleId,
        vendorUserId = 1,
        startedAt = startedAt,
        locationSharingConsentedAt = Instant.EPOCH,
    )

    private fun newService(
        activeAssignment: VehicleAssignment?,
        hub: VehicleLocationHub,
        outbox: VehicleLocationHistoryOutboxRepository = FakeVehicleLocationHistoryOutboxRepository(),
        vehicleRepository: VehicleRepository = FakeVehicleRepository(companyIdByVehicleId = emptyMap()),
        proximityAlertService: ProximityAlertService = FakeProximityAlertService(),
        recordTelemetryResult: Boolean = true,
        metrics: VehicleTrackingMetrics = NoOpVehicleTrackingMetrics,
        locationRepository: VehicleLocationRepository = NoOpVehicleLocationRepository,
        pauseIntervals: List<VehicleAssignmentPauseInterval> = emptyList(),
        userRestrictionChecker: UserRestrictionChecker = UserRestrictionChecker { false },
    ): VehicleTrackingServiceI {
        val assignmentService =
            FakeVehicleAssignmentService(
                activeAssignment = activeAssignment,
                recordTelemetryResult = recordTelemetryResult,
                pauseIntervals = pauseIntervals,
            )
        return VehicleTrackingServiceI(
            vehicleAssignmentService = assignmentService,
            vehicleRepository = vehicleRepository,
            cellIndexer = H3CellIndexer(),
            hub = hub,
            outbox = outbox,
            proximityAlertService = proximityAlertService,
            tx = NoopTransactionalRunner(),
            locationRepository = locationRepository,
            vehicleShiftPauseService = assignmentService,
            metrics = metrics,
            userRestrictionChecker = userRestrictionChecker,
        )
    }
}

private class FakeVehicleRepository(
    private val companyIdByVehicleId: Map<Long, Long>,
) : VehicleRepository {
    override suspend fun create(
        companyId: Long,
        label: String,
        licensePlate: String,
        pictureUrl: String?,
    ) = error("not exercised by this test")

    override suspend fun findById(vehicleId: Long): Vehicle? =
        companyIdByVehicleId[vehicleId]?.let { companyId ->
            Vehicle(
                id = vehicleId,
                companyId = companyId,
                label = "v$vehicleId",
                licensePlate = "PLATE-$vehicleId",
                pictureUrl = null,
                createdAt = Instant.now(),
            )
        }

    override suspend fun findByIdForUpdate(vehicleId: Long): Vehicle? = findById(vehicleId)

    override suspend fun findAllByCompany(companyId: Long) = error("not exercised by this test")

    override suspend fun findPageByCompany(
        companyId: Long,
        limit: Int,
        cursor: IdKeysetCursor?,
    ) = error("not exercised by this test")

    override suspend fun findAllIdsByCompany(companyId: Long) =
        companyIdByVehicleId
            .filterValues { it == companyId }
            .keys
            .sorted()

    override suspend fun findByCompanyAndPlate(
        companyId: Long,
        licensePlate: String,
    ) = error("not exercised by this test")

    override suspend fun updateDetails(
        vehicleId: Long,
        companyId: Long,
        licensePlate: String,
        pictureUrl: String?,
        pictureStorageKey: String?,
        expectedVersion: Long,
    ) = error("not exercised by this test")

    override suspend fun archive(vehicleId: Long) = error("not exercised by this test")

    override suspend fun updatePictureUrl(
        vehicleId: Long,
        pictureUrl: String?,
        pictureStorageKey: String?,
        expectedVersion: Long?,
    ) = error("not exercised by this test")

    override suspend fun clearPhotoConsentAttestedBy(userId: Long) = error("not exercised by this test")
}

private class FakeProximityAlertService : ProximityAlertService {
    data class Evaluation(
        val vehicleId: Long,
        val assignmentId: Long,
        val companyId: Long,
        val locationSequence: Long,
        val latitude: Double,
        val longitude: Double,
    )

    val evaluations = mutableListOf<Evaluation>()

    // Distinct from evaluations.size: proves the *batch call itself* happened once per
    // ingestTelemetry invocation, regardless of how many points ended up in that one call.
    var evaluateBatchCallCount = 0
        private set

    override suspend fun evaluateBatch(batch: ProximityAlertBatch) {
        evaluateBatchCallCount++
        batch.points.forEach { point ->
            evaluations +=
                Evaluation(
                    vehicleId = batch.vehicleId,
                    assignmentId = batch.assignmentId,
                    companyId = batch.companyId,
                    locationSequence = point.locationSequence,
                    latitude = point.geoPoint.latitude,
                    longitude = point.geoPoint.longitude,
                )
        }
    }
}

private class FakeVehicleAssignmentService(
    private val activeAssignment: VehicleAssignment?,
    private val recordTelemetryResult: Boolean,
    private val pauseIntervals: List<VehicleAssignmentPauseInterval> = emptyList(),
) : VehicleAssignmentService,
    VehicleShiftPauseService {
    private var nextLocationSequence = 1L

    override suspend fun pauseActiveAssignment(
        vendorUserId: Long,
    ): AppResult<VehicleAssignment, VehicleAssignmentError> = error("not exercised by this test")

    override suspend fun resumeActiveAssignment(
        vendorUserId: Long,
    ): AppResult<VehicleAssignment, VehicleAssignmentError> = error("not exercised by this test")

    override suspend fun findPauseIntervals(assignmentId: Long): List<VehicleAssignmentPauseInterval> =
        pauseIntervals.filter { it.assignmentId == assignmentId }

    override suspend fun link(
        vendorUserId: Long,
        vehicleId: Long,
        sessionFamilyId: String,
        shareLocationWithCustomers: Boolean,
        expectedCurrentAssignmentId: Long?,
        actorCapacity: DriverActorCapacity,
        driverContactSharingEnabled: Boolean,
    ): AppResult<VehicleAssignment, VehicleAssignmentError> = error("not exercised by this test")

    override suspend fun unlink(
        vendorUserId: Long,
        vehicleId: Long,
    ): AppResult<Unit, VehicleAssignmentError> = error("not exercised by this test")

    override suspend fun endActiveAssignment(
        adminUserId: Long,
        vehicleId: Long,
    ): AppResult<Unit, VehicleAssignmentError> = error("not exercised by this test")

    override suspend fun endActiveAssignmentForVendorInCompany(
        vendorUserId: Long,
        companyId: Long,
    ) = error("not exercised by this test")

    override suspend fun endAllActiveAssignmentsForCompany(companyId: Long) = error("not exercised by this test")

    override suspend fun findAllForCompany(companyId: Long) = error("not exercised by this test")

    override fun notifyEndedAssignments(assignments: List<VehicleAssignment>) = Unit

    override suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment? = activeAssignment

    override suspend fun findActiveDetailsForVendor(
        vendorUserId: Long,
        sessionFamilyId: String?,
    ): ActiveVehicleAssignment? = error("not exercised by this test")

    override suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment? = error("not exercised by this test")

    override suspend fun recordTelemetryReceived(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
        receivedAt: Instant,
    ): Boolean =
        recordTelemetryResult &&
            (activeAssignment?.sessionFamilyId == null || activeAssignment.sessionFamilyId == sessionFamilyId)

    override suspend fun reserveTelemetrySequences(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
        pointCount: Int,
    ): TelemetrySequenceReservation? {
        require(pointCount > 0)
        if (!recordTelemetryReceived(assignmentId, vendorUserId, sessionFamilyId, Instant.now())) return null

        return TelemetrySequenceReservation(
            firstSequence = nextLocationSequence.also { nextLocationSequence += pointCount },
            receivedAt = Instant.now(),
        )
    }
}

private class FakeVehicleLocationHub(
    private val acceptUpdates: Boolean = true,
) : VehicleLocationHub {
    val published = mutableListOf<VehicleLocationUpdate>()
    private val latestByVehicleId = mutableMapOf<Long, VehicleLocationUpdate>()

    override fun publish(update: VehicleLocationUpdate) {
        published += update
        latestByVehicleId[update.vehicleId] = update
    }

    override fun publishIfCurrent(update: VehicleLocationUpdate): Boolean {
        if (!acceptUpdates) return false
        publish(update)
        return true
    }

    override fun markOffline(vehicleId: Long) = error("not exercised by this test")

    override fun lastKnownLocation(vehicleId: Long): VehicleLocationUpdate? = latestByVehicleId[vehicleId]

    override fun subscribeNear(
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): Flow<VehicleLiveEvent> = error("not exercised by this test")

    override fun snapshotNear(
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): List<VehicleLocationUpdate> = error("not exercised by this test")
}

private class FakeVehicleLocationHistoryOutboxRepository(
    private val failEnqueue: Boolean = false,
) : VehicleLocationHistoryOutboxRepository {
    val enqueuedBatches = mutableListOf<List<VehicleLocationUpdate>>()
    val enqueued get() = enqueuedBatches.flatten()

    override suspend fun currentDatabaseTime(): Instant = Instant.now()

    override suspend fun enqueue(updates: List<VehicleLocationUpdate>) {
        if (failEnqueue) error("simulated durable history outbox failure")
        if (updates.isNotEmpty()) enqueuedBatches += updates.toList()
    }

    override suspend fun claimBatch(
        now: Instant,
        limit: Int,
    ): ClaimedOutboxBatch = error("not exercised by this test")

    override suspend fun deleteProcessed(ids: Collection<Long>): Int = error("not exercised by this test")

    override suspend fun findOldestPendingTimestamps(): PendingOutboxTimestamps? = null

    override suspend fun findExistingIdempotencyKeys(keys: Set<UUID>): Set<UUID> =
        enqueued.mapTo(HashSet()) { it.idempotencyKey }.intersect(keys)

    override suspend fun scheduleRetry(
        ids: Collection<Long>,
        nextAttemptAt: Instant,
        failureType: String,
    ): Int = error("not exercised by this test")

    override suspend fun markFailed(
        id: Long,
        failedAt: Instant,
        failureType: String,
    ): Boolean = error("not exercised by this test")

    override suspend fun purgeOlderThan(cutoff: Instant): Int = error("not exercised by this test")
}
