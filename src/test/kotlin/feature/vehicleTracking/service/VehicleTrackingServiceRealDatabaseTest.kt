/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.data.repository.CompanyMembershipRepositoryI
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.proximityNotification.domain.ProximityAlertService
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertBatch
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentTelemetryPort
import com.mozgobolt.feature.vehicleAssignment.domain.model.TelemetrySequenceReservation
import com.mozgobolt.feature.vehicleAssignment.link
import com.mozgobolt.feature.vehicleAssignment.service.VehicleAssignmentServiceI
import com.mozgobolt.feature.vehicleAssignment.service.VehicleAssignmentStaleSessionReaper
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationHistoryOutboxTable
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationsTable
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationHistoryOutboxRepositoryI
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationRepositoryI
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryError
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryPoint
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEvent
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class VehicleTrackingServiceRealDatabaseTest {
    private class RecordingProximityAlertService : ProximityAlertService {
        var evaluation: ProximityAlertBatch? = null

        override suspend fun evaluateBatch(batch: ProximityAlertBatch) {
            evaluation = batch
        }
    }

    private class FailingAfterOutboxInsert(
        private val delegate: VehicleLocationHistoryOutboxRepository,
    ) : VehicleLocationHistoryOutboxRepository by delegate {
        override suspend fun enqueue(updates: List<VehicleLocationUpdate>) {
            delegate.enqueue(updates)
            error("simulated failure after durable staging")
        }
    }

    @Test
    fun `only the session that started a shift can publish its GPS coordinates`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val vehicleId =
                tx.transactional {
                    val company =
                        companyRepository.create(
                            name = "Device-bound shift company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    membershipRepository.addIfAbsent(company.id, 1, CompanyRole.ADMIN)
                    checkNotNull(vehicleRepository.create(company.id, "Device-bound van", "SESSION-123")).id
                }
            val familyA = "10000000-0000-0000-0000-000000000001"
            val familyB = "20000000-0000-0000-0000-000000000002"
            val assignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = assignmentRepository,
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = NoOpVehicleLocationHub(),
                    tx = tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val assignment =
                assignmentService
                    .link(
                        vendorUserId = 1,
                        vehicleId = vehicleId,
                        sessionFamilyId = familyA,
                        shareLocationWithCustomers = false,
                        expectedCurrentAssignmentId = null,
                    ).fold(
                        onSuccess = { it },
                        onError = { fail("shift start failed: $it") },
                    )

            val outbox = VehicleLocationHistoryOutboxRepositoryI()
            val service =
                VehicleTrackingServiceI(
                    vehicleAssignmentService = assignmentService,
                    vehicleRepository = vehicleRepository,
                    cellIndexer = H3CellIndexer(),
                    hub = NoOpVehicleLocationHub(),
                    outbox = outbox,
                    proximityAlertService = RecordingProximityAlertService(),
                    tx = tx,
                    locationRepository = VehicleLocationRepositoryI(),
                    vehicleShiftPauseService = assignmentService,
                    vehicleAssignmentTelemetry = assignmentService,
                )
            val point =
                TelemetryPoint(
                    latitude = 47.5316,
                    longitude = 21.6273,
                    recordedAt = assignment.startedAt.plusSeconds(1),
                )

            val secondDeviceResult =
                service.prepareTelemetry(
                    vendorUserId = 1,
                    sessionFamilyId = familyB,
                    points = listOf(point),
                )
            secondDeviceResult.fold(
                onSuccess = { fail("a second login session must not publish the active shift's location") },
                onError = { assertEquals(TelemetryError.SHIFT_OWNED_BY_ANOTHER_SESSION, it) },
            )
            assertNull(
                tx.transactional { assignmentRepository.findActiveForVendor(1)?.lastTelemetryAt },
                "rejected GPS must not refresh the active shift heartbeat",
            )
            assertEquals(
                0L,
                tx.transactional { VehicleLocationHistoryOutboxTable.selectAll().count() },
                "rejected GPS must not enter the durable history outbox",
            )

            service
                .ingestTelemetry(
                    vendorUserId = 1,
                    sessionFamilyId = familyA,
                    points = listOf(point),
                ).fold(
                    onSuccess = {},
                    onError = { fail("starter session should be allowed to publish GPS: $it") },
                )
            assertEquals(
                1L,
                tx.transactional { VehicleLocationHistoryOutboxTable.selectAll().count() },
            )
        }
    }

    @Test
    fun `telemetry passes the active vehicle company to proximity alerts`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val (companyId, vehicleId) =
                tx.transactional {
                    val company =
                        companyRepository.create(
                            name = "Tracking transaction company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    membershipRepository.addIfAbsent(company.id, 1, CompanyRole.ADMIN)
                    company.id to checkNotNull(vehicleRepository.create(company.id, "Tracking van", "TRACK-123")).id
                }
            val assignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = assignmentRepository,
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = NoOpVehicleLocationHub(),
                    tx = tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val assignment =
                assignmentService
                    .link(
                        vendorUserId = 1,
                        vehicleId = vehicleId,
                        shareLocationWithCustomers = true,
                    ).fold(
                        onSuccess = { it },
                        onError = { error("failed to create telemetry test assignment: $it") },
                    )
            val cellIndexer = H3CellIndexer()
            val outbox = VehicleLocationHistoryOutboxRepositoryI()
            val locationRepository = VehicleLocationRepositoryI()
            val proximityAlertService = RecordingProximityAlertService()
            val service =
                VehicleTrackingServiceI(
                    vehicleAssignmentService = assignmentService,
                    vehicleRepository = vehicleRepository,
                    cellIndexer = cellIndexer,
                    hub = NoOpVehicleLocationHub(),
                    outbox = outbox,
                    proximityAlertService = proximityAlertService,
                    tx = tx,
                    locationRepository = locationRepository,
                    vehicleShiftPauseService = assignmentService,
                    vehicleAssignmentTelemetry = assignmentService,
                )
            val recordedAt = assignment.startedAt.plusSeconds(1)

            val result =
                service.ingestTelemetry(
                    vendorUserId = 1,
                    points =
                        listOf(
                            TelemetryPoint(
                                latitude = 47.4979,
                                longitude = 19.0402,
                                recordedAt = recordedAt,
                            ),
                        ),
                )

            result.fold(
                onSuccess = { assertEquals(Unit, it) },
                onError = { fail("expected telemetry success but got $it") },
            )
            val stagedSnapshot =
                tx.transactionalReadOnlySnapshot {
                    locationRepository.findLiveStateSnapshot(Duration.ofMinutes(5))
                }
            assertEquals(1, stagedSnapshot.latestLocations.size)
            assertEquals(assignment.id, stagedSnapshot.latestLocations.single().assignmentId)
            assertEquals(1L, stagedSnapshot.latestLocations.single().locationSequence)

            val worker =
                VehicleLocationHistoryOutboxWorker(
                    outbox = outbox,
                    repository = locationRepository,
                    tx = tx,
                    backgroundScope = ApplicationBackgroundScope(),
                )
            assertEquals(1, worker.processBatchOnce())
            val persistedSnapshot =
                tx.transactionalReadOnlySnapshot {
                    locationRepository.findLiveStateSnapshot(Duration.ofMinutes(5))
                }
            assertEquals(1, persistedSnapshot.latestLocations.size)
            assertEquals(1L, persistedSnapshot.latestLocations.single().locationSequence)
            val evaluation = requireNotNull(proximityAlertService.evaluation)
            assertEquals(vehicleId, evaluation.vehicleId)
            assertEquals(companyId, evaluation.companyId)
            assertEquals(assignment.id, evaluation.assignmentId)
            assertEquals(1L, evaluation.points.single().locationSequence)
            assertEquals(1L, evaluation.latestReservedLocationSequence)
            assertEquals(GeoPoint(47.4979, 19.0402), evaluation.points.single().geoPoint)
        }
    }

    @Test
    fun `telemetry is not published when the stale reaper ends its assignment after lookup`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val assignmentStartedAt = Instant.now().minus(Duration.ofHours(13))
            val vehicleId =
                tx.transactional {
                    val company =
                        companyRepository.create(
                            name = "Stale telemetry company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    membershipRepository.addIfAbsent(company.id, 1, CompanyRole.ADMIN)
                    checkNotNull(vehicleRepository.create(company.id, "Stale telemetry van", "STALE-123")).id
                }
            val seededAssignment =
                tx.transactional {
                    assignmentRepository.startAssignment(vehicleId, 1, assignmentStartedAt)
                        ?: error("failed to create stale telemetry test assignment")
                }
            val hub = RecordingVehicleLocationHub()
            val assignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = assignmentRepository,
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = hub,
                    tx = tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val reaper =
                VehicleAssignmentStaleSessionReaper(
                    vehicleAssignmentRepository = assignmentRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = hub,
                    tx = tx,
                    backgroundScope = ApplicationBackgroundScope(),
                )
            val racingAssignmentService = ReapBeforeRecordingTelemetry(assignmentService, reaper)
            val outbox = VehicleLocationHistoryOutboxRepositoryI()
            val proximityAlertService = RecordingProximityAlertService()
            val service =
                VehicleTrackingServiceI(
                    vehicleAssignmentService = racingAssignmentService,
                    vehicleRepository = vehicleRepository,
                    cellIndexer = H3CellIndexer(),
                    hub = hub,
                    outbox = outbox,
                    proximityAlertService = proximityAlertService,
                    tx = tx,
                    locationRepository = VehicleLocationRepositoryI(),
                    vehicleShiftPauseService = assignmentService,
                    vehicleAssignmentTelemetry = racingAssignmentService,
                )

            val result =
                service.ingestTelemetry(
                    vendorUserId = 1,
                    points =
                        listOf(
                            TelemetryPoint(
                                latitude = 47.4979,
                                longitude = 19.0402,
                                recordedAt = Instant.now(),
                            ),
                        ),
                )

            result.fold(
                onSuccess = { fail("expected stale assignment rejection but telemetry was accepted") },
                onError = { assertEquals(TelemetryError.NOT_LINKED_TO_VEHICLE, it) },
            )
            assertEquals(1, racingAssignmentService.endedAssignments)
            assertTrue(hub.published.isEmpty(), "an assignment ended before heartbeat acceptance must not publish")
            assertEquals(
                0L,
                tx.transactional { VehicleLocationHistoryOutboxTable.selectAll().count() },
                "rejected telemetry must not enter the durable history outbox",
            )
            assertNull(proximityAlertService.evaluation, "rejected telemetry must not trigger buyer-facing alerts")
            assertNull(assignmentService.findActiveForVendor(1))
            assertEquals(seededAssignment.id, racingAssignmentService.endedAssignmentId)
        }
    }

    @Test
    fun `sequence reservation and durable history staging roll back together`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val vehicleId =
                tx.transactional {
                    val company =
                        companyRepository.create(
                            name = "Atomic history staging company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    membershipRepository.addIfAbsent(company.id, 1, CompanyRole.ADMIN)
                    checkNotNull(vehicleRepository.create(company.id, "History staging van", "HIST-OUTBOX")).id
                }
            val assignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = assignmentRepository,
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = NoOpVehicleLocationHub(),
                    tx = tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val sessionFamilyId = "30000000-0000-0000-0000-000000000003"
            val assignment =
                assignmentService
                    .link(
                        vendorUserId = 1,
                        vehicleId = vehicleId,
                        sessionFamilyId = sessionFamilyId,
                        shareLocationWithCustomers = false,
                        expectedCurrentAssignmentId = null,
                    ).fold(
                        onSuccess = { it },
                        onError = { error("failed to create history staging assignment: $it") },
                    )
            val service =
                VehicleTrackingServiceI(
                    vehicleAssignmentService = assignmentService,
                    vehicleRepository = vehicleRepository,
                    cellIndexer = H3CellIndexer(),
                    hub = NoOpVehicleLocationHub(),
                    outbox = FailingAfterOutboxInsert(VehicleLocationHistoryOutboxRepositoryI()),
                    proximityAlertService = RecordingProximityAlertService(),
                    tx = tx,
                    locationRepository = VehicleLocationRepositoryI(),
                    vehicleShiftPauseService = assignmentService,
                    vehicleAssignmentTelemetry = assignmentService,
                )

            assertFailsWith<IllegalStateException> {
                service.prepareTelemetry(
                    vendorUserId = 1,
                    sessionFamilyId = sessionFamilyId,
                    points =
                        listOf(
                            TelemetryPoint(
                                latitude = 47.4979,
                                longitude = 19.0402,
                                recordedAt = assignment.startedAt.plusSeconds(1),
                            ),
                        ),
                )
            }

            val assignmentAfterFailure =
                tx.transactional {
                    VehicleAssignmentsTable
                        .selectAll()
                        .where { VehicleAssignmentsTable.id eq assignment.id }
                        .single()
                }
            assertEquals(0L, assignmentAfterFailure[VehicleAssignmentsTable.lastLocationSequence])
            assertNull(assignmentAfterFailure[VehicleAssignmentsTable.lastTelemetryAt])
            assertEquals(0L, tx.transactional { VehicleLocationHistoryOutboxTable.selectAll().count() })
        }
    }

    @Test
    fun `concurrent duplicate clientEventId batches serialize on assignment lock without burning sequence gaps`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val vehicleId =
                tx.transactional {
                    val company =
                        companyRepository.create(
                            name = "Sequence gap test company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    membershipRepository.addIfAbsent(company.id, 1, CompanyRole.ADMIN)
                    checkNotNull(vehicleRepository.create(company.id, "Sequence van", "SEQ-001")).id
                }
            val sessionFamilyId = UUID.randomUUID().toString()
            val assignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = assignmentRepository,
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = NoOpVehicleLocationHub(),
                    tx = tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val assignment =
                assignmentService
                    .link(
                        vendorUserId = 1,
                        vehicleId = vehicleId,
                        sessionFamilyId = sessionFamilyId,
                        shareLocationWithCustomers = false,
                        expectedCurrentAssignmentId = null,
                    ).fold(
                        onSuccess = { it },
                        onError = { fail("shift start failed: $it") },
                    )
            val firstEnqueueStarted = CompletableDeferred<Unit>()
            val releaseFirstEnqueue = CompletableDeferred<Unit>()
            val realOutbox = VehicleLocationHistoryOutboxRepositoryI()
            val blockingOutbox =
                object : VehicleLocationHistoryOutboxRepository by realOutbox {
                    override suspend fun enqueue(updates: List<VehicleLocationUpdate>) {
                        if (updates.isNotEmpty() && firstEnqueueStarted.complete(Unit)) {
                            releaseFirstEnqueue.await()
                        }
                        realOutbox.enqueue(updates)
                    }
                }
            val service =
                VehicleTrackingServiceI(
                    vehicleAssignmentService = assignmentService,
                    vehicleRepository = vehicleRepository,
                    cellIndexer = H3CellIndexer(),
                    hub = NoOpVehicleLocationHub(),
                    outbox = blockingOutbox,
                    proximityAlertService = RecordingProximityAlertService(),
                    tx = tx,
                    locationRepository = VehicleLocationRepositoryI(),
                    vehicleShiftPauseService = assignmentService,
                    vehicleAssignmentTelemetry = assignmentService,
                )
            val sharedEventIds = List(5) { UUID.randomUUID() }
            val points =
                sharedEventIds.mapIndexed { idx, eventId ->
                    TelemetryPoint(
                        latitude = 47.4979 + idx * 0.0001,
                        longitude = 19.0402,
                        recordedAt = assignment.startedAt.plusSeconds(idx.toLong() + 1L),
                        clientEventId = eventId,
                        clientSequence = idx.toLong() + 1L,
                    )
                }

            runBlocking {
                coroutineScope {
                    val first =
                        async(Dispatchers.IO) {
                            service.prepareTelemetry(1, sessionFamilyId, points)
                        }
                    firstEnqueueStarted.await()
                    val duplicate =
                        async(Dispatchers.IO) {
                            service.prepareTelemetry(1, sessionFamilyId, points)
                        }
                    // Give the duplicate batch time to reach the assignment FOR NO KEY UPDATE lock.
                    kotlinx.coroutines.delay(100)
                    releaseFirstEnqueue.complete(Unit)

                    val firstPlan = first.await().fold(onSuccess = { it }, onError = { fail("first failed: $it") })
                    val dupPlan = duplicate.await().fold(onSuccess = { it }, onError = { fail("dup failed: $it") })
                    assertEquals(5, firstPlan.updates.size)
                    assertEquals(0, dupPlan.updates.size)
                }
            }

            val finalSeq =
                tx.transactional {
                    VehicleAssignmentsTable
                        .selectAll()
                        .where { VehicleAssignmentsTable.id eq assignment.id }
                        .single()[VehicleAssignmentsTable.lastLocationSequence]
                }
            assertEquals(5L, finalSeq, "duplicate concurrent retry must not burn sequence numbers")
        }
    }

    @Test
    fun `fresh instance with empty hub rejects implausible jump using outbox-only point`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val vehicleId =
                tx.transactional {
                    val company =
                        companyRepository.create(
                            name = "Outbox jump guard company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    membershipRepository.addIfAbsent(company.id, 1, CompanyRole.ADMIN)
                    checkNotNull(vehicleRepository.create(company.id, "Jump guard van", "OUTBOX-JUMP")).id
                }
            val sessionFamilyId = UUID.randomUUID().toString()
            val startedAt = Instant.now().minusSeconds(120)
            tx.transactional {
                assignmentRepository.startAssignment(
                    vehicleId = vehicleId,
                    vendorUserId = 1,
                    startedAt = startedAt,
                    locationSharingConsentedAt = null,
                    sessionFamilyId = sessionFamilyId,
                ) ?: error("failed to seed active assignment")
            }
            val assignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = assignmentRepository,
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = NoOpVehicleLocationHub(),
                    tx = tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val outbox = VehicleLocationHistoryOutboxRepositoryI()
            val locationRepository = VehicleLocationRepositoryI()
            val cellIndexer = H3CellIndexer()
            val instanceA =
                VehicleTrackingServiceI(
                    vehicleAssignmentService = assignmentService,
                    vehicleRepository = vehicleRepository,
                    cellIndexer = cellIndexer,
                    hub = InMemoryVehicleLocationHub(cellIndexer),
                    outbox = outbox,
                    proximityAlertService = RecordingProximityAlertService(),
                    tx = tx,
                    locationRepository = locationRepository,
                    vehicleShiftPauseService = assignmentService,
                    vehicleAssignmentTelemetry = assignmentService,
                )
            val budapestTime = Instant.now().minusSeconds(30)
            instanceA
                .ingestTelemetry(
                    vendorUserId = 1,
                    sessionFamilyId = sessionFamilyId,
                    points =
                        listOf(
                            TelemetryPoint(
                                latitude = 47.4979,
                                longitude = 19.0402,
                                recordedAt = budapestTime,
                            ),
                        ),
                ).fold(
                    onSuccess = {},
                    onError = { fail("expected initial point to stage in outbox, got $it") },
                )
            assertEquals(0L, tx.transactional { VehicleLocationsTable.selectAll().count() })
            assertEquals(1L, tx.transactional { VehicleLocationHistoryOutboxTable.selectAll().count() })

            // Fresh/restarted instance with an empty hub must still load the outbox-only Budapest point.
            val freshInstance =
                VehicleTrackingServiceI(
                    vehicleAssignmentService = assignmentService,
                    vehicleRepository = vehicleRepository,
                    cellIndexer = cellIndexer,
                    hub = InMemoryVehicleLocationHub(cellIndexer),
                    outbox = outbox,
                    proximityAlertService = RecordingProximityAlertService(),
                    tx = tx,
                    locationRepository = locationRepository,
                    vehicleShiftPauseService = assignmentService,
                    vehicleAssignmentTelemetry = assignmentService,
                )
            val teleportPlan =
                freshInstance
                    .prepareTelemetry(
                        vendorUserId = 1,
                        sessionFamilyId = sessionFamilyId,
                        points =
                            listOf(
                                TelemetryPoint(
                                    latitude = 47.5316,
                                    longitude = 21.6273,
                                    recordedAt = budapestTime.plusSeconds(10),
                                ),
                            ),
                    ).fold(
                        onSuccess = { it },
                        onError = { fail("expected prepareTelemetry success with empty plan, got $it") },
                    )

            assertTrue(
                teleportPlan.updates.isEmpty(),
                "fresh instance must reject >200 km/h jump anchored by outbox-only point",
            )
            assertTrue(teleportPlan.liveUpdates.isEmpty())
            assertEquals(1L, tx.transactional { VehicleLocationHistoryOutboxTable.selectAll().count() })
        }
    }

    private class ReapBeforeRecordingTelemetry(
        private val delegate: VehicleAssignmentServiceI,
        private val reaper: VehicleAssignmentStaleSessionReaper,
    ) : VehicleAssignmentService by delegate,
        VehicleAssignmentTelemetryPort {
        var endedAssignments = 0
            private set
        var endedAssignmentId: Long? = null
            private set

        override suspend fun recordTelemetryReceived(
            assignmentId: Long,
            vendorUserId: Long,
            sessionFamilyId: String,
            receivedAt: Instant,
        ): Boolean {
            endedAssignments = reaper.expireStaleAssignments()
            if (endedAssignments > 0) endedAssignmentId = assignmentId
            return delegate.recordTelemetryReceived(assignmentId, vendorUserId, sessionFamilyId, receivedAt)
        }

        override suspend fun lockActiveAssignmentForTelemetry(
            assignmentId: Long,
            vendorUserId: Long,
            sessionFamilyId: String,
        ): Boolean {
            endedAssignments = reaper.expireStaleAssignments()
            if (endedAssignments > 0) endedAssignmentId = assignmentId
            return delegate.lockActiveAssignmentForTelemetry(assignmentId, vendorUserId, sessionFamilyId)
        }

        override suspend fun reserveTelemetrySequences(
            assignmentId: Long,
            vendorUserId: Long,
            sessionFamilyId: String,
            pointCount: Int,
        ): TelemetrySequenceReservation? {
            endedAssignments = reaper.expireStaleAssignments()
            if (endedAssignments > 0) endedAssignmentId = assignmentId
            return delegate.reserveTelemetrySequences(assignmentId, vendorUserId, sessionFamilyId, pointCount)
        }
    }

    private class RecordingVehicleLocationHub : VehicleLocationHub {
        val published = mutableListOf<VehicleLocationUpdate>()

        override fun publish(update: VehicleLocationUpdate) {
            published += update
        }

        override fun markOffline(vehicleId: Long) = Unit

        override fun lastKnownLocation(vehicleId: Long): VehicleLocationUpdate? =
            published.lastOrNull { it.vehicleId == vehicleId }

        override fun subscribeNear(
            latitude: Double,
            longitude: Double,
            radiusKm: Double,
        ): Flow<VehicleLiveEvent> = emptyFlow()

        override fun snapshotNear(
            latitude: Double,
            longitude: Double,
            radiusKm: Double,
        ): List<VehicleLocationUpdate> = emptyList()
    }
}
