/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.service

import com.mozgobolt.core.data.media.MediaDeletionOutboxRepositoryI
import com.mozgobolt.core.domain.audit.NoOpSecurityAuditLog
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.feature.company.CompanyTestHarness
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.company.withRealCompanyDatabase
import com.mozgobolt.feature.companyFavorite.data.repository.CompanyFavoriteRepositoryI
import com.mozgobolt.feature.sync.data.repository.SyncHintOutboxRepositoryI
import com.mozgobolt.feature.sync.data.repository.SyncRepositoryI
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.sync.service.SyncServiceI
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import com.mozgobolt.feature.vehicleAssignment.link
import com.mozgobolt.feature.vehicleAssignment.service.VehicleAssignmentServiceI
import com.mozgobolt.feature.vehicleAssignment.testSessionFamilyId
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationHistoryOutboxRepositoryI
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationRepositoryI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CompanyAssignmentSyncRealDatabaseTest {
    private data class AssignmentRaceSetup(
        val companyToDeleteId: Long,
        val oldVehicleId: Long,
        val newVehicleId: Long,
        val oldAssignmentId: Long,
    )

    private data class AssignmentRaceServices(
        val syncService: FakeSyncService,
        val assignmentService: VehicleAssignmentServiceI,
        val companyService: CompanyServiceI,
    )

    @Test
    fun `deleting a company syncs ended assignments owned by former members`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val company =
                harness.service.createCompany(creatorUserId = 1, name = "Former Member Assignment Company").fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )
            harness.service.joinCompany(userId = 2, inviteCode = company.inviteCode).fold(
                onSuccess = {},
                onError = { error("setup failed: $it") },
            )

            val assignmentId =
                harness.tx.transactional {
                    val vehicle =
                        checkNotNull(
                            VehicleRepositoryI().create(
                                companyId = company.id,
                                label = "Former Member Truck",
                                licensePlate = "FORMER-ASSIGN",
                            ),
                        )
                    val assignment =
                        checkNotNull(
                            VehicleAssignmentRepositoryI().startAssignment(
                                vehicleId = vehicle.id,
                                vendorUserId = 2,
                                startedAt = Instant.parse("2026-01-01T00:00:00Z"),
                            ),
                        )
                    check(
                        VehicleAssignmentRepositoryI()
                            .endAssignment(assignment.id, Instant.parse("2026-01-01T01:00:00Z")),
                    )
                    assignment.id
                }

            harness.service.leaveCompany(userId = 2, companyId = company.id).fold(
                onSuccess = {},
                onError = { error("former member leave failed: $it") },
            )
            harness.service.deleteCompany(adminUserId = 1, companyId = company.id).fold(
                onSuccess = {},
                onError = { error("delete failed: $it") },
            )

            val assignmentDeleteEvents =
                harness.syncService.recorded.filter {
                    it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT && it.operation == SyncOperation.DELETE
                }
            assertEquals(listOf(2L to assignmentId), assignmentDeleteEvents.map { it.userId to it.entityId })
        }
    }

    @Test
    fun `company deletion records vehicle tombstones for active and archived vehicles`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val companyRepository = CompanyRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val syncService =
                SyncServiceI(
                    syncRepository = SyncRepositoryI(),
                    tx = harness.tx,
                    syncHintOutboxRepository = SyncHintOutboxRepositoryI(),
                )
            val assignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = VehicleAssignmentRepositoryI(),
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = harness.membershipRepository,
                    syncService = syncService,
                    hub = NoOpVehicleLocationHub(),
                    tx = harness.tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val companyService =
                CompanyServiceI(
                    companyRepository = companyRepository,
                    membershipRepository = harness.membershipRepository,
                    companyFavoriteRepository = CompanyFavoriteRepositoryI(),
                    vehicleRepository = vehicleRepository,
                    vehicleAssignmentService = assignmentService,
                    syncService = syncService,
                    tx = harness.tx,
                    mediaDeletionOutboxRepository = MediaDeletionOutboxRepositoryI(),
                    auditLog = NoOpSecurityAuditLog,
                    idempotencyEraser = {},
                )
            val company =
                companyService.createCompany(creatorUserId = 1, name = "Vehicle Tombstone Company").fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )
            companyService.joinCompany(userId = 2, inviteCode = company.inviteCode).fold(
                onSuccess = {},
                onError = { error("setup failed: $it") },
            )
            val (activeVehicleId, archivedVehicleId) =
                harness.tx.transactional {
                    val activeVehicle =
                        checkNotNull(
                            vehicleRepository.create(
                                companyId = company.id,
                                label = "Active vehicle",
                                licensePlate = "SYNC-ACTIVE",
                            ),
                        )
                    val archivedVehicle =
                        checkNotNull(
                            vehicleRepository.create(
                                companyId = company.id,
                                label = "Archived vehicle",
                                licensePlate = "SYNC-ARCHIVED",
                            ),
                        )
                    check(vehicleRepository.archive(archivedVehicle.id))
                    syncService.recordChanges(
                        listOf(activeVehicle.id, archivedVehicle.id).flatMap { vehicleId ->
                            SyncChange.forUsers(
                                userIds = listOf(1L, 2L),
                                entityType = SyncEntityType.VEHICLE,
                                entityId = vehicleId,
                                operation = SyncOperation.UPSERT,
                            )
                        },
                    )
                    activeVehicle.id to archivedVehicle.id
                }

            companyService.deleteCompany(adminUserId = 1, companyId = company.id).fold(
                onSuccess = {},
                onError = { error("delete failed: $it") },
            )

            assertNull(harness.tx.transactional { vehicleRepository.findById(activeVehicleId) })
            assertNull(harness.tx.transactional { vehicleRepository.findById(archivedVehicleId) })
            val vehicleEvents =
                listOf(1L, 2L).flatMap { userId ->
                    syncService
                        .changesSince(userId, cursor = 0, limit = null)
                        .events
                        .filter { it.entityType == SyncEntityType.VEHICLE }
                        .map { Triple(userId, it.entityId, it.operation) }
                }
            assertEquals(
                setOf(
                    Triple(1L, activeVehicleId, SyncOperation.UPSERT),
                    Triple(1L, archivedVehicleId, SyncOperation.UPSERT),
                    Triple(2L, activeVehicleId, SyncOperation.UPSERT),
                    Triple(2L, archivedVehicleId, SyncOperation.UPSERT),
                    Triple(1L, activeVehicleId, SyncOperation.DELETE),
                    Triple(1L, archivedVehicleId, SyncOperation.DELETE),
                    Triple(2L, activeVehicleId, SyncOperation.DELETE),
                    Triple(2L, archivedVehicleId, SyncOperation.DELETE),
                ),
                vehicleEvents.toSet(),
            )
        }
    }

    @Test
    fun `link racing company deletion cannot leave a deleted assignment as a later sync upsert`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val setup = seedAssignmentRace(harness)

            val deleteLockAcquired = CompletableDeferred<Unit>()
            val allowDeletionToContinue = CompletableDeferred<Unit>()
            val companyRepository =
                BlockingCompanyRepository(
                    delegate = CompanyRepositoryI(),
                    blockedCompanyId = setup.companyToDeleteId,
                    lockAcquired = deleteLockAcquired,
                    releaseLock = allowDeletionToContinue,
                )
            val services = createRaceServices(harness, companyRepository)

            coroutineScope {
                val deletion =
                    async(Dispatchers.IO) {
                        services.companyService.deleteCompany(adminUserId = 1, companyId = setup.companyToDeleteId)
                    }
                withTimeout(5_000) { deleteLockAcquired.await() }

                val link =
                    async(Dispatchers.IO) {
                        services.assignmentService.link(
                            vendorUserId = 1,
                            vehicleId = setup.newVehicleId,
                            shareLocationWithCustomers = false,
                            expectedCurrentAssignmentId = setup.oldAssignmentId,
                        )
                    }
                try {
                    assertNull(
                        withTimeoutOrNull(250) { link.await() },
                        "link must wait for the old company lock before comparing its expected assignment",
                    )
                } finally {
                    allowDeletionToContinue.complete(Unit)
                }

                withTimeout(5_000) { link.await() }.fold(
                    onSuccess = { error("link must not replace an assignment deleted with its company") },
                    onError = { assertEquals(VehicleAssignmentError.STALE_ASSIGNMENT, it) },
                )

                deletion.await().fold(onSuccess = {}, onError = { error("company delete failed: $it") })
            }

            val oldAssignmentOperations =
                services.syncService.recorded
                    .filter {
                        it.userId == 1L &&
                            it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT &&
                            it.entityId == setup.oldAssignmentId
                    }.map { it.operation }
            assertEquals(
                listOf(SyncOperation.DELETE),
                oldAssignmentOperations,
            )
            assertNull(harness.tx.transactional { VehicleAssignmentRepositoryI().findActiveForVendor(1) })
            assertNull(harness.tx.transactional { VehicleRepositoryI().findById(setup.oldVehicleId) })
            assertEquals(
                0L,
                harness.tx.transactional {
                    VehicleAssignmentRepositoryI().findAllForCompany(setup.companyToDeleteId).count().toLong()
                },
            )
        }
    }

    private suspend fun seedAssignmentRace(harness: CompanyTestHarness): AssignmentRaceSetup {
        val companyToDelete =
            harness.service.createCompany(creatorUserId = 1, name = "Assignment Race Company").fold(
                onSuccess = { it },
                onError = { error("setup failed: $it") },
            )
        val survivingCompany =
            harness.service.createCompany(creatorUserId = 2, name = "Surviving Assignment Company").fold(
                onSuccess = { it },
                onError = { error("setup failed: $it") },
            )
        harness.service.joinCompany(userId = 1, inviteCode = survivingCompany.inviteCode).fold(
            onSuccess = {},
            onError = { error("setup failed: $it") },
        )

        return harness.tx.transactional {
            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val oldVehicle =
                checkNotNull(
                    vehicleRepository.create(companyToDelete.id, "Old vehicle", "ASSIGNMENT-RACE-OLD"),
                )
            val newVehicle =
                checkNotNull(
                    vehicleRepository.create(survivingCompany.id, "New vehicle", "ASSIGNMENT-RACE-NEW"),
                )
            val assignment =
                checkNotNull(
                    assignmentRepository.startAssignment(
                        oldVehicle.id,
                        vendorUserId = 1,
                        startedAt = Instant.now(),
                        locationSharingConsentedAt = null,
                        sessionFamilyId = testSessionFamilyId(1),
                    ),
                )
            AssignmentRaceSetup(companyToDelete.id, oldVehicle.id, newVehicle.id, assignment.id)
        }
    }

    private fun createRaceServices(
        harness: CompanyTestHarness,
        companyRepository: BlockingCompanyRepository,
    ): AssignmentRaceServices {
        val syncService = FakeSyncService()
        val vehicleRepository = VehicleRepositoryI()
        val assignmentService =
            VehicleAssignmentServiceI(
                vehicleAssignmentRepository = VehicleAssignmentRepositoryI(),
                companyRepository = companyRepository,
                vehicleRepository = vehicleRepository,
                membershipRepository = harness.membershipRepository,
                syncService = syncService,
                hub = NoOpVehicleLocationHub(),
                tx = harness.tx,
                vehicleLocationRepository = VehicleLocationRepositoryI(),
                vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
            )
        val companyService =
            CompanyServiceI(
                companyRepository = companyRepository,
                membershipRepository = harness.membershipRepository,
                companyFavoriteRepository = CompanyFavoriteRepositoryI(),
                vehicleRepository = vehicleRepository,
                vehicleAssignmentService = assignmentService,
                syncService = syncService,
                tx = harness.tx,
                mediaDeletionOutboxRepository = MediaDeletionOutboxRepositoryI(),
                auditLog = NoOpSecurityAuditLog,
                idempotencyEraser = {},
            )

        return AssignmentRaceServices(syncService, assignmentService, companyService)
    }

    private class BlockingCompanyRepository(
        private val delegate: com.mozgobolt.feature.company.domain.CompanyRepository,
        private val blockedCompanyId: Long,
        private val lockAcquired: CompletableDeferred<Unit>,
        private val releaseLock: CompletableDeferred<Unit>,
    ) : com.mozgobolt.feature.company.domain.CompanyRepository by delegate {
        private val firstLock =
            java.util.concurrent.atomic
                .AtomicBoolean(true)

        override suspend fun findByIdForUpdate(companyId: Long) =
            delegate.findByIdForUpdate(companyId).also { company ->
                if (companyId == blockedCompanyId && firstLock.compareAndSet(true, false)) {
                    lockAcquired.complete(Unit)
                    releaseLock.await()
                }
            }
    }
}
