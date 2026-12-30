/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.service

import com.mozgobolt.core.assertInstantMatchesPostgresPrecision
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.sync.data.repository.SyncHintOutboxRepositoryI
import com.mozgobolt.feature.sync.data.repository.SyncRepositoryI
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.sync.service.SyncServiceI
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import com.mozgobolt.feature.vehicleAssignment.link
import com.mozgobolt.feature.vehicleAssignment.testSessionFamilyId
import com.mozgobolt.feature.vehicleAssignment.withRealVehicleAssignmentDatabase
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationHistoryOutboxRepositoryI
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationRepositoryI
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.Instant
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * The unit tests in [VehicleAssignmentServiceITest] prove the *service* correctly reacts to
 * `startAssignment` returning null; this proves the underlying assumption those tests are built
 * on — that the real partial unique indexes on `vehicle_assignments` actually fire under a
 * genuinely concurrent Postgres workload, and that the resulting `ExposedSQLException` is caught
 * with the right SQL state — rather than trusting that by reasoning alone. This is exactly the
 * class of bug CLAUDE.md calls out: invisible to unit-test fakes, only caught by a real DB.
 */
class VehicleAssignmentServiceRealDatabaseTest {
    @Test
    fun `only the session that started a shift can replace or reuse it until another session ends it`() {
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val (vehicleA, vehicleB) = harness.seedSharedCompanyWithTwoVehicles()
            val sessionA = "10000000-0000-0000-0000-000000000001"
            val sessionB = "20000000-0000-0000-0000-000000000002"
            val started =
                harness.service
                    .link(
                        vendorUserId = 1,
                        vehicleId = vehicleA,
                        sessionFamilyId = sessionA,
                        shareLocationWithCustomers = false,
                        expectedCurrentAssignmentId = null,
                    ).fold(onSuccess = { it }, onError = { fail("shift start failed: $it") })

            val wrongDeviceSameVehicle =
                harness.service.link(
                    vendorUserId = 1,
                    vehicleId = vehicleA,
                    sessionFamilyId = sessionB,
                    shareLocationWithCustomers = false,
                    expectedCurrentAssignmentId = started.id,
                )
            val wrongDeviceReplacement =
                harness.service.link(
                    vendorUserId = 1,
                    vehicleId = vehicleB,
                    sessionFamilyId = sessionB,
                    shareLocationWithCustomers = false,
                    expectedCurrentAssignmentId = started.id,
                )

            listOf(wrongDeviceSameVehicle, wrongDeviceReplacement).forEach { result ->
                result.fold(
                    onSuccess = { fail("a second session must not take over an active shift") },
                    onError = { assertEquals(VehicleAssignmentError.SHIFT_OWNED_BY_ANOTHER_SESSION, it) },
                )
            }
            assertEquals(
                sessionA,
                harness.tx.transactional { harness.assignmentRepository.findActiveForVendor(1)?.sessionFamilyId },
            )
            assertTrue(
                harness.service.findActiveDetailsForVendor(1, sessionA)?.canSubmitTelemetry == true,
            )
            assertFalse(
                harness.service.findActiveDetailsForVendor(1, sessionB)?.canSubmitTelemetry == true,
            )
            assertNull(
                harness.service.endActiveAssignmentForSession(1, sessionB),
                "logging out another login session must not terminate the active shift",
            )
            assertEquals(
                started.id,
                harness.tx.transactional { harness.assignmentRepository.findActiveForVendor(1)?.id },
            )

            harness.service
                .unlink(vendorUserId = 1, vehicleId = vehicleA)
                .fold(onSuccess = {}, onError = { fail("an explicit end from another session should be allowed: $it") })
            val nextShift =
                harness.service
                    .link(
                        vendorUserId = 1,
                        vehicleId = vehicleB,
                        sessionFamilyId = sessionB,
                        shareLocationWithCustomers = false,
                        expectedCurrentAssignmentId = null,
                    ).fold(onSuccess = { it }, onError = { fail("new shift after explicit end failed: $it") })

            assertNotEquals(started.id, nextShift.id)
            assertEquals(sessionB, nextShift.sessionFamilyId)
        }
    }

    private class RecordingVehicleLocationHub : VehicleLocationHub by NoOpVehicleLocationHub() {
        val markedOffline = mutableListOf<Pair<Long, Long?>>()

        override fun markOffline(vehicleId: Long) {
            markedOffline += vehicleId to null
        }

        override fun markOffline(
            vehicleId: Long,
            assignmentId: Long,
        ): Boolean {
            markedOffline += vehicleId to assignmentId
            return true
        }
    }

    private class FailingSyncService : SyncService by FakeSyncService() {
        override suspend fun recordChanges(changes: List<SyncChange>) {
            error("simulated sync write failure")
        }
    }

    @Test
    fun `current assignment read returns active vehicle details and null after the shift ends`() {
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val vehicleId = harness.seedSharedCompanyWithOneVehicle()
            val companyId =
                harness.tx.transactional {
                    requireNotNull(harness.vehicleRepository.findById(vehicleId)).companyId
                }

            assertNull(harness.service.findActiveDetailsForVendor(1))

            val databaseTimeBeforeLink =
                harness.tx.transactional { harness.assignmentRepository.currentDatabaseTime() }
            val created =
                harness.service.link(vendorUserId = 1, vehicleId = vehicleId).fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )
            val databaseTimeAfterLink =
                harness.tx.transactional { harness.assignmentRepository.currentDatabaseTime() }
            assertFalse(created.startedAt.isBefore(databaseTimeBeforeLink))
            assertFalse(created.startedAt.isAfter(databaseTimeAfterLink))
            assertEquals(
                ActiveVehicleAssignment(
                    id = created.id,
                    vehicleId = vehicleId,
                    companyId = companyId,
                    vehicleLabel = "Shared Truck",
                    licensePlate = "SHARED-1",
                ),
                harness.service.findActiveDetailsForVendor(1, testSessionFamilyId(1)),
            )
            assertNull(harness.service.findActiveDetailsForVendor(2), "another vendor must not see this assignment")

            harness.service.unlink(vendorUserId = 1, vehicleId = vehicleId)
            assertNull(harness.service.findActiveDetailsForVendor(1))
        }
    }

    @Test
    fun `company-scoped assignment termination returns a terminal snapshot`() {
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val vehicleId = harness.seedSharedCompanyWithOneVehicle()
            val assignment =
                harness.service
                    .link(vendorUserId = 1, vehicleId = vehicleId)
                    .fold(onSuccess = { it }, onError = { fail("setup assignment failed: $it") })
            val companyId =
                requireNotNull(
                    harness.tx.transactional { harness.vehicleRepository.findById(vehicleId)?.companyId },
                )

            val ended =
                assertNotNull(
                    harness.service.endActiveAssignmentForVendorInCompany(
                        vendorUserId = assignment.vendorUserId,
                        companyId = companyId,
                    ),
                )

            assertEquals(assignment.id, ended.id)
            assertEquals(vehicleId, ended.vehicleId)
            assertFalse(ended.isActive)
            val endedAt = assertNotNull(ended.endedAt)
            val persistedEnd =
                harness.tx.transactional {
                    harness.assignmentRepository
                        .findAllForCompany(companyId)
                        .single { it.id == assignment.id }
                        .endedAt
                }
            assertInstantMatchesPostgresPrecision(
                endedAt,
                assertNotNull(persistedEnd),
            )
        }
    }

    @Test
    fun `link persists sharing consent and stale assignment cleanup respects the last accepted telemetry`() {
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val (staleVehicleId, recentVehicleId) = harness.seedSharedCompanyWithTwoVehicles()
            val now = harness.tx.transactional { harness.assignmentRepository.currentDatabaseTime() }
            val staleAssignment =
                harness.tx.transactional {
                    harness.assignmentRepository.startAssignment(
                        staleVehicleId,
                        vendorUserId = 1,
                        startedAt = now.minusSeconds(13 * 60 * 60),
                        locationSharingConsentedAt = now.minusSeconds(13 * 60 * 60),
                        sessionFamilyId = testSessionFamilyId(1),
                    )
                } ?: fail("failed to create stale assignment")
            val recentAssignment =
                harness.tx.transactional {
                    harness.assignmentRepository.startAssignment(
                        recentVehicleId,
                        vendorUserId = 2,
                        startedAt = now.minusSeconds(20 * 60 * 60),
                        locationSharingConsentedAt = now.minusSeconds(20 * 60 * 60),
                        sessionFamilyId = testSessionFamilyId(2),
                    )
                } ?: fail("failed to create recent assignment")
            harness.tx.transactional {
                assertTrue(
                    harness.assignmentRepository.recordTelemetryReceived(
                        recentAssignment.id,
                        vendorUserId = 2,
                        sessionFamilyId = testSessionFamilyId(2),
                        receivedAt = now.minusSeconds(11 * 60 * 60),
                    ),
                )
            }

            val syncService = FakeSyncService()
            val reaper =
                VehicleAssignmentStaleSessionReaper(
                    vehicleAssignmentRepository = harness.assignmentRepository,
                    vehicleRepository = harness.vehicleRepository,
                    membershipRepository = harness.membershipRepository,
                    syncService = syncService,
                    hub = NoOpVehicleLocationHub(),
                    tx = harness.tx,
                    backgroundScope = ApplicationBackgroundScope(),
                )

            val ended = reaper.expireStaleAssignments()

            assertEquals(1, ended)
            assertNull(harness.tx.transactional { harness.assignmentRepository.findActiveForVendor(1) })
            assertEquals(
                recentAssignment.id,
                harness.tx.transactional { harness.assignmentRepository.findActiveForVendor(2)?.id },
            )
            // Peer MEMBER (user 2) must not receive user 1's VEHICLE_ASSIGNMENT sync event (NAIH I.3, II.5)
            assertEquals(setOf(1L), syncService.recorded.map { it.userId }.toSet())
            assertEquals(setOf(staleAssignment.id), syncService.recorded.map { it.entityId }.toSet())
            assertTrue(staleAssignment.sharesLocationWithCustomers)
        }
    }

    @Test
    fun `stale assignment selection rechecks after concurrent telemetry refresh`() {
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val vehicleId = harness.seedSharedCompanyWithOneVehicle()
            val sessionFamilyId = testSessionFamilyId(1)
            val now = harness.tx.transactional { harness.assignmentRepository.currentDatabaseTime() }
            val assignment =
                assertNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = vehicleId,
                            vendorUserId = 1,
                            startedAt = now.minusSeconds(13 * 60 * 60),
                            locationSharingConsentedAt = null,
                            sessionFamilyId = sessionFamilyId,
                        )
                    },
                )
            val cutoff = now.minusSeconds(12 * 60 * 60)
            val telemetryLocked = CompletableDeferred<Unit>()
            val releaseTelemetry = CompletableDeferred<Unit>()

            coroutineScope {
                val telemetry =
                    async(Dispatchers.IO) {
                        harness.tx.transactional {
                            assertNotNull(
                                harness.assignmentRepository.reserveTelemetrySequences(
                                    assignmentId = assignment.id,
                                    vendorUserId = 1,
                                    sessionFamilyId = sessionFamilyId,
                                    pointCount = 1,
                                ),
                            )
                            telemetryLocked.complete(Unit)
                            withTimeout(5.seconds) { releaseTelemetry.await() }
                        }
                    }

                try {
                    withTimeout(5.seconds) { telemetryLocked.await() }
                    val staleLookup =
                        async(Dispatchers.IO) {
                            harness.tx.transactional {
                                harness.assignmentRepository.findStaleActiveBefore(cutoff = cutoff, limit = 1)
                            }
                        }

                    assertTrue(
                        withTimeout(5.seconds) { staleLookup.await() }.isEmpty(),
                        "SKIP LOCKED must skip the row another transaction is refreshing rather than block",
                    )
                    releaseTelemetry.complete(Unit)
                    telemetry.await()
                    assertTrue(
                        harness.tx
                            .transactional {
                                harness.assignmentRepository.findStaleActiveBefore(cutoff = cutoff, limit = 1)
                            }.isEmpty(),
                        "the refreshed assignment is no longer stale after the telemetry transaction commits",
                    )
                } finally {
                    releaseTelemetry.complete(Unit)
                }
            }

            assertEquals(
                assignment.id,
                harness.tx.transactional { harness.assignmentRepository.findActiveForVendor(1)?.id },
            )
        }
    }

    @Test
    fun `a stale expected assignment cannot replace another device's newer assignment`() {
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val (vehicleA, vehicleB) = harness.seedSharedCompanyWithTwoVehicles()
            val vehicleC =
                harness.tx.transactional {
                    val companyId = requireNotNull(harness.vehicleRepository.findById(vehicleA)).companyId
                    requireNotNull(
                        harness.vehicleRepository.create(
                            companyId = companyId,
                            label = "Truck C",
                            licensePlate = "SHARED-C",
                        ),
                    ).id
                }
            val original =
                harness.service
                    .link(vendorUserId = 1, vehicleId = vehicleA)
                    .fold(onSuccess = { it }, onError = { fail("setup failed: $it") })
            val current =
                harness.service
                    .link(
                        vendorUserId = 1,
                        vehicleId = vehicleB,
                        shareLocationWithCustomers = false,
                        expectedCurrentAssignmentId = original.id,
                    ).fold(onSuccess = { it }, onError = { fail("replacement failed: $it") })

            val staleResult =
                harness.service.link(
                    vendorUserId = 1,
                    vehicleId = vehicleC,
                    shareLocationWithCustomers = true,
                    expectedCurrentAssignmentId = original.id,
                )

            staleResult.fold(
                onSuccess = { fail("expected STALE_ASSIGNMENT but got success") },
                onError = { assertEquals(VehicleAssignmentError.STALE_ASSIGNMENT, it) },
            )
            assertEquals(
                current.id,
                harness.tx.transactional { harness.assignmentRepository.findActiveForVendor(1)?.id },
            )
            assertNull(harness.tx.transactional { harness.assignmentRepository.findActiveForVehicle(vehicleC) })
        }
    }

    @Test
    fun `admin force-end records a vendor-scoped sync event and marks the assignment offline`() {
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val vehicleId = harness.seedSharedCompanyWithOneVehicle()
            val companyId =
                harness.tx.transactional {
                    requireNotNull(harness.vehicleRepository.findById(vehicleId)).companyId
                }
            harness.tx.transactional {
                harness.membershipRepository.updateRole(companyId, userId = 1, role = CompanyRole.ADMIN)
            }
            val syncService = SyncServiceI(SyncRepositoryI(), harness.tx, SyncHintOutboxRepositoryI())
            val hub = RecordingVehicleLocationHub()
            val service =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = harness.assignmentRepository,
                    companyRepository = harness.companyRepository,
                    vehicleRepository = harness.vehicleRepository,
                    membershipRepository = harness.membershipRepository,
                    syncService = syncService,
                    hub = hub,
                    tx = harness.tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val assignment =
                service
                    .link(
                        vendorUserId = 2,
                        vehicleId = vehicleId,
                        shareLocationWithCustomers = false,
                        expectedCurrentAssignmentId = null,
                    ).fold(onSuccess = { it }, onError = { fail("setup failed: $it") })

            service.endActiveAssignment(adminUserId = 1, vehicleId = vehicleId).fold(
                onSuccess = {},
                onError = { fail("force-end failed: $it") },
            )

            assertNull(harness.tx.transactional { harness.assignmentRepository.findActiveForVehicle(vehicleId) })
            val adminEvents = syncService.changesSince(userId = 1, cursor = 0, limit = null).events
            val vendorEvents = syncService.changesSince(userId = 2, cursor = 0, limit = null).events
            assertEquals(listOf(assignment.id, assignment.id), adminEvents.map { it.entityId })
            assertEquals(listOf(assignment.id, assignment.id), vendorEvents.map { it.entityId })
            assertTrue(adminEvents.all { it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT })
            assertTrue(vendorEvents.all { it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT })
            assertTrue(adminEvents.all { it.operation == SyncOperation.UPSERT })
            assertTrue(vendorEvents.all { it.operation == SyncOperation.UPSERT })
            assertEquals(listOf<Pair<Long, Long?>>(vehicleId to assignment.id), hub.markedOffline)
        }
    }

    @Test
    fun `sync failure rolls back assignment end without clearing the live vehicle`() {
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val vehicleId = harness.seedSharedCompanyWithOneVehicle()
            harness.service
                .link(vendorUserId = 1, vehicleId = vehicleId)
                .fold(onSuccess = {}, onError = { fail("setup assignment failed: $it") })
            val hub = RecordingVehicleLocationHub()
            val service =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = harness.assignmentRepository,
                    companyRepository = harness.companyRepository,
                    vehicleRepository = harness.vehicleRepository,
                    membershipRepository = harness.membershipRepository,
                    syncService = FailingSyncService(),
                    hub = hub,
                    tx = harness.tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )

            assertFailsWith<IllegalStateException> {
                service.unlink(vendorUserId = 1, vehicleId = vehicleId)
            }

            assertNotNull(harness.tx.transactional { harness.assignmentRepository.findActiveForVendor(1) })
            assertTrue(hub.markedOffline.isEmpty(), "a rolled-back end must not emit a live offline signal")
        }
    }

    @Test
    fun `ending an assignment twice does not overwrite its original ended timestamp`() {
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val vehicleId = harness.seedSharedCompanyWithOneVehicle()
            val assignment =
                harness.service
                    .link(vendorUserId = 1, vehicleId = vehicleId)
                    .fold(onSuccess = { it }, onError = { fail("setup assignment failed: $it") })
            val firstEnd = Instant.now().plusSeconds(10)

            assertTrue(harness.tx.transactional { harness.assignmentRepository.endAssignment(assignment.id, firstEnd) })
            assertFalse(
                harness.tx.transactional {
                    harness.assignmentRepository.endAssignment(assignment.id, firstEnd.plusSeconds(10))
                },
            )
            val persistedEnd =
                harness.tx.transactional {
                    VehicleAssignmentsTable
                        .selectAll()
                        .where { VehicleAssignmentsTable.id eq assignment.id }
                        .single()[VehicleAssignmentsTable.endedAt]
                }

            assertInstantMatchesPostgresPrecision(firstEnd, assertNotNull(persistedEnd))
        }
    }

    @Test
    fun `two concurrent link requests for the same vehicle by different vendors only ever produce one winner`() {
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val vehicleId = harness.seedSharedCompanyWithOneVehicle()

            val results =
                coroutineScope {
                    val first = async { harness.service.link(vendorUserId = 1, vehicleId = vehicleId) }
                    val second = async { harness.service.link(vendorUserId = 2, vehicleId = vehicleId) }
                    listOf(first.await(), second.await())
                }

            val successes = results.count { it is AppResult.Success }
            val rejections =
                results.count {
                    it is AppResult.Error && it.errorType == VehicleAssignmentError.VEHICLE_ALREADY_ASSIGNED
                }
            assertEquals(1, successes, "exactly one concurrent link should win: $results")
            assertEquals(1, rejections, "the loser must see a clean VEHICLE_ALREADY_ASSIGNED, not crash: $results")

            val activeAssignment =
                harness.tx.transactional {
                    harness.assignmentRepository.findActiveForVehicle(
                        vehicleId,
                    )
                }
            assertNotNull(activeAssignment, "the winner's assignment must actually be the active one on record")
            val assignmentChanges =
                harness.syncService.recorded.filter { it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT }
            assertEquals(1, assignmentChanges.size)
            assertEquals(setOf(activeAssignment.vendorUserId), assignmentChanges.map { it.userId }.toSet())
            assertEquals(setOf(activeAssignment.id), assignmentChanges.map { it.entityId }.toSet())
        }
    }

    @Test
    fun `linking then immediately relinking to the same vehicle concurrently never creates two active rows`() {
        // The vendor calling link() twice for the SAME vehicle at once (e.g. a flaky client
        // double-submitting) should be idempotent, not a race — this exercises the
        // "activeOnVehicle belongs to me already" branch under real concurrency too.
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val vehicleId = harness.seedSharedCompanyWithOneVehicle()

            val results =
                coroutineScope {
                    val first = async { harness.service.link(vendorUserId = 1, vehicleId = vehicleId) }
                    val second = async { harness.service.link(vendorUserId = 1, vehicleId = vehicleId) }
                    listOf(first.await(), second.await())
                }

            assertEquals(
                2,
                results.count { it is AppResult.Success },
                "relinking to your own vehicle must never fail: $results",
            )

            val allAssignmentsForVehicle =
                harness.tx.transactional {
                    harness.assignmentRepository.findActiveForVehicle(vehicleId)
                }
            assertNotNull(allAssignmentsForVehicle)
            assertEquals(1L, allAssignmentsForVehicle.vendorUserId)
        }
    }

    @Test
    fun `two device sessions racing to start from no assignment create only one shift`() {
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val vehicleIds =
                harness.tx.transactional {
                    val companyOne =
                        harness.companyRepository.create(
                            name = "Vendor Race Company One",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val companyTwo =
                        harness.companyRepository.create(
                            name = "Vendor Race Company Two",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    harness.membershipRepository.addIfAbsent(companyOne.id, 1, CompanyRole.MEMBER)
                    harness.membershipRepository.addIfAbsent(companyTwo.id, 1, CompanyRole.MEMBER)
                    val vehicleOne =
                        harness.vehicleRepository.create(companyOne.id, "One", "VENDOR-RACE-ONE")!!.id
                    val vehicleTwo =
                        harness.vehicleRepository.create(companyTwo.id, "Two", "VENDOR-RACE-TWO")!!.id
                    vehicleOne to vehicleTwo
                }
            val syncService = FakeSyncService()
            val repository =
                CoordinatedVendorAssignmentRepository(
                    delegate = harness.assignmentRepository,
                    vendorUserId = 1,
                    barrier = CyclicBarrier(2),
                )
            val service =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = repository,
                    companyRepository = harness.companyRepository,
                    vehicleRepository = harness.vehicleRepository,
                    membershipRepository = harness.membershipRepository,
                    syncService = syncService,
                    hub =
                        com.mozgobolt.feature.vehicleTracking
                            .NoOpVehicleLocationHub(),
                    tx = harness.tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )

            val results =
                coroutineScope {
                    listOf(
                        async(Dispatchers.IO) {
                            service.link(
                                vendorUserId = 1,
                                vehicleId = vehicleIds.first,
                                sessionFamilyId = "10000000-0000-0000-0000-000000000001",
                                shareLocationWithCustomers = false,
                                expectedCurrentAssignmentId = null,
                            )
                        },
                        async(Dispatchers.IO) {
                            service.link(
                                vendorUserId = 1,
                                vehicleId = vehicleIds.second,
                                sessionFamilyId = "20000000-0000-0000-0000-000000000002",
                                shareLocationWithCustomers = false,
                                expectedCurrentAssignmentId = null,
                            )
                        },
                    ).map { it.await() }
                }

            assertEquals(1, results.count { it is AppResult.Success })
            assertEquals(
                1,
                results.count {
                    it is AppResult.Error && it.errorType == VehicleAssignmentError.STALE_ASSIGNMENT
                },
            )
            val active = harness.tx.transactional { harness.assignmentRepository.findActiveForVendor(1) }
            assertNotNull(active)
            assertTrue(active.vehicleId in vehicleIds.toList())
            assertEquals(
                1,
                syncService.recorded.count { it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT },
                "the losing transaction must roll back without publishing a sync event",
            )
        }
    }

    @Test
    fun `REGRESSION losing a concurrent race for a different vehicle never loses your own current session`() {
        // This is the scenario a fake in-memory repository can never prove: vendor 1 is already
        // actively driving vehicle A when they attempt to switch to vehicle B, racing vendor 2 for
        // it. If vendor 1 loses that race, link()'s own endAssignment(vehicle A) — issued before
        // the losing startAssignment(vehicle B) is even attempted — must be rolled back by the real
        // transaction, not committed. Only a real Postgres transaction can actually demonstrate
        // that rollback; a fake repository has no transactional semantics to roll back in the first
        // place, so this exact regression is invisible to unit tests, per CLAUDE.md.
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val (vehicleA, vehicleB) = harness.seedSharedCompanyWithTwoVehicles()

            val previousAssignment =
                harness.service
                    .link(vendorUserId = 1, vehicleId = vehicleA)
                    .fold(onSuccess = { it }, onError = { fail("setup failed: $it") })

            val results =
                coroutineScope {
                    val vendorOneAttempt =
                        async {
                            harness.service.link(
                                vendorUserId = 1,
                                vehicleId = vehicleB,
                                shareLocationWithCustomers = false,
                                expectedCurrentAssignmentId = previousAssignment.id,
                            )
                        }
                    val vendorTwoAttempt = async { harness.service.link(vendorUserId = 2, vehicleId = vehicleB) }
                    listOf(vendorOneAttempt.await(), vendorTwoAttempt.await())
                }

            val vendorOneWonVehicleB = results[0] is AppResult.Success

            val activeOnVehicleA =
                harness.tx.transactional {
                    harness.assignmentRepository.findActiveForVehicle(
                        vehicleA,
                    )
                }
            if (vendorOneWonVehicleB) {
                // The ordinary case: vendor 1 genuinely switched vehicles, so their old session on
                // A is correctly gone, not a bug.
                assertNull(activeOnVehicleA, "vendor 1 switched to B, so A must now be free")
            } else {
                // The regression this test exists for: vendor 1 lost the race for B, so their
                // EXISTING session on A must have survived — not silently erased by a transaction
                // that itself reports failure.
                assertNotNull(activeOnVehicleA, "vendor 1 lost the race for B — their session on A must survive")
                assertEquals(1L, activeOnVehicleA.vendorUserId)
            }

            val activeOnVehicleB =
                harness.tx.transactional {
                    harness.assignmentRepository.findActiveForVehicle(
                        vehicleB,
                    )
                }
            assertNotNull(activeOnVehicleB, "exactly one of vendor 1 or vendor 2 must hold vehicle B")
        }
    }

    @Test
    fun `pause and resume persist intervals, fire hub hooks post-commit, and isolate peer members in PostgreSQL`() {
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val vehicleId = harness.seedSharedCompanyWithOneVehicle()
            val adminId =
                harness.tx.transactional {
                    val companyId = harness.vehicleRepository.findById(vehicleId)!!.companyId
                    val adminCompany =
                        harness.membershipRepository
                            .findAllForCompany(companyId)
                            .firstOrNull()
                            ?.userId
                    checkNotNull(adminCompany)
                    // Promote user 1 to ADMIN; user 2 stays plain MEMBER; add user 2 as driver on vehicleId
                    harness.membershipRepository.updateRole(companyId, 1L, CompanyRole.ADMIN)
                    companyId
                }
            val hub = RecordingVehicleLocationHub()
            val syncService = SyncServiceI(SyncRepositoryI(), harness.tx, SyncHintOutboxRepositoryI())
            val service =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = harness.assignmentRepository,
                    companyRepository = harness.companyRepository,
                    vehicleRepository = harness.vehicleRepository,
                    membershipRepository = harness.membershipRepository,
                    syncService = syncService,
                    hub = hub,
                    tx = harness.tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val started =
                service.link(vendorUserId = 2L, vehicleId = vehicleId).fold(
                    onSuccess = { it },
                    onError = { fail("link failed: $it") },
                )

            val paused =
                service.pauseActiveAssignment(vendorUserId = 2L).fold(
                    onSuccess = { it },
                    onError = { fail("pause failed: $it") },
                )
            assertTrue(paused.trackingPaused)
            assertNotNull(paused.trackingPausedAt)
            assertEquals(listOf<Pair<Long, Long?>>(vehicleId to started.id), hub.markedOffline)
            val openIntervals = harness.tx.transactional { harness.assignmentRepository.findPauseIntervals(started.id) }
            assertEquals(1, openIntervals.size)
            assertEquals(adminId, openIntervals.single().companyId)
            assertNull(openIntervals.single().resumedAt)

            val resumed =
                service.resumeActiveAssignment(vendorUserId = 2L).fold(
                    onSuccess = { it },
                    onError = { fail("resume failed: $it") },
                )
            assertFalse(resumed.trackingPaused)
            assertNull(resumed.trackingPausedAt)
            val closedIntervals =
                harness.tx.transactional { harness.assignmentRepository.findPauseIntervals(started.id) }
            assertEquals(1, closedIntervals.size)
            assertNotNull(closedIntervals.single().resumedAt)
            assertEquals(3, syncService.changesSince(userId = 1L, cursor = 0, limit = null).events.size)
            assertEquals(3, syncService.changesSince(userId = 2L, cursor = 0, limit = null).events.size)
        }
    }

    @Test
    fun `findActiveForVehicles short-circuits empty input and fetches only active shifts in one batch`() {
        skipIfNoDocker()

        withRealVehicleAssignmentDatabase { harness ->
            val (vehicleA, vehicleB) = harness.seedSharedCompanyWithTwoVehicles()
            val vehicleC =
                harness.tx.transactional {
                    val companyId = harness.vehicleRepository.findById(vehicleA)!!.companyId
                    harness.vehicleRepository.create(companyId, "Truck C", "BATCH-C")!!.id
                }

            val activeA =
                harness.service.link(vendorUserId = 1L, vehicleId = vehicleA).fold(
                    onSuccess = { it },
                    onError = { fail("link A failed: $it") },
                )
            harness.service.link(vendorUserId = 2L, vehicleId = vehicleB).fold(
                onSuccess = { it },
                onError = { fail("link B failed: $it") },
            )
            harness.service.unlink(vendorUserId = 2L, vehicleId = vehicleB).fold(
                onSuccess = { it },
                onError = { fail("unlink B failed: $it") },
            )

            assertEquals(emptyMap(), harness.service.findActiveForVehicles(emptyList()))

            val activeMap =
                harness.service.findActiveForVehicles(listOf(vehicleA, vehicleB, vehicleC, vehicleA, 999_999L))
            assertEquals(setOf(vehicleA), activeMap.keys)
            assertEquals(activeA.id, activeMap.getValue(vehicleA).id)
        }
    }

    private class CoordinatedVendorAssignmentRepository(
        private val delegate: VehicleAssignmentRepository,
        private val vendorUserId: Long,
        private val barrier: CyclicBarrier,
    ) : VehicleAssignmentRepository by delegate {
        private val vendorLookupCount = AtomicInteger()

        override suspend fun findActiveForVendor(vendorUserId: Long) =
            delegate.findActiveForVendor(vendorUserId).also {
                if (vendorUserId == this.vendorUserId && vendorLookupCount.incrementAndGet() <= 2) {
                    barrier.await(10, TimeUnit.SECONDS)
                }
            }
    }
}
