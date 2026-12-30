/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.service

import com.mozgobolt.core.data.media.MediaDeletionOutboxRepositoryI
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.audit.NoOpSecurityAuditLog
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.data.repository.CompanyMembershipRepositoryI
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.CompanyError
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.domain.renameCompany
import com.mozgobolt.feature.company.service.CompanyServiceI
import com.mozgobolt.feature.companyFavorite.data.repository.CompanyFavoriteRepositoryI
import com.mozgobolt.feature.sync.data.database.SyncHintOutboxTable
import com.mozgobolt.feature.sync.data.repository.SyncHintOutboxRepositoryI
import com.mozgobolt.feature.sync.data.repository.SyncRepositoryI
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncEvent
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehicleUpdate
import com.mozgobolt.feature.vehicle.service.FakeImageSanitizer
import com.mozgobolt.feature.vehicle.service.FakeImageStorage
import com.mozgobolt.feature.vehicle.service.FakeVirusScanner
import com.mozgobolt.feature.vehicle.service.VehicleServiceI
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleAssignment.link
import com.mozgobolt.feature.vehicleAssignment.service.VehicleAssignmentServiceI
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationHistoryOutboxRepositoryI
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationRepositoryI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

private const val FANOUT_MEMBER_COUNT = 64
private const val SHARED_MUTATION_COUNT = 12

class SyncFanOutStressRealDatabaseTest {
    private data class StressSetup(
        val companyId: Long,
        val vehicleId: Long,
        val memberUserIds: List<Long>,
        val outsiderUserId: Long,
    )

    private data class DeviceCursorRead(
        val userId: Long,
        val events: List<SyncEvent>,
    )

    private data class OutboxReference(
        val userId: Long,
        val eventId: Long,
        val target: SyncHintDeliveryTarget,
    )

    @Test
    fun `many members on independent device cursors catch up after concurrent shared changes`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val userRepository = UserRepositoryI()
            val setup =
                tx.transactional {
                    val company =
                        companyRepository.create(
                            name = "Sync fan-out stress",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val memberUserIds =
                        (0 until FANOUT_MEMBER_COUNT).map { index ->
                            val user =
                                checkNotNull(
                                    userRepository.createUser(
                                        email = "sync-fanout-$index@example.test",
                                        password = "test-hash-$index",
                                        name = "Sync Member $index",
                                        role = UserRole.VENDOR,
                                    ),
                                )
                            val role = if (index < 2) CompanyRole.ADMIN else CompanyRole.MEMBER
                            checkNotNull(membershipRepository.addIfAbsent(company.id, user.id, role))
                            user.id
                        }
                    val vehicle =
                        checkNotNull(
                            vehicleRepository.create(
                                companyId = company.id,
                                label = "Sync stress vehicle",
                                licensePlate = "SYNC-BASE",
                            ),
                        )
                    val outsider =
                        checkNotNull(
                            userRepository.createUser(
                                email = "sync-fanout-outsider@example.test",
                                password = "test-hash-outsider",
                                name = "Unrelated User",
                                role = UserRole.VENDOR,
                            ),
                        )
                    StressSetup(company.id, vehicle.id, memberUserIds, outsider.id)
                }

            val deliveryTargets = setOf(SyncHintDeliveryTarget.FCM, SyncHintDeliveryTarget.PUBNUB)
            val outboxRepository = SyncHintOutboxRepositoryI()
            val syncService =
                SyncServiceI(
                    syncRepository = SyncRepositoryI(),
                    tx = tx,
                    syncHintOutboxRepository = outboxRepository,
                    syncHintDeliveryTargets = deliveryTargets,
                )
            val assignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = assignmentRepository,
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = syncService,
                    hub = NoOpVehicleLocationHub(),
                    tx = tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val companyService =
                CompanyServiceI(
                    companyRepository = companyRepository,
                    membershipRepository = membershipRepository,
                    companyFavoriteRepository = CompanyFavoriteRepositoryI(),
                    vehicleRepository = vehicleRepository,
                    vehicleAssignmentService = assignmentService,
                    syncService = syncService,
                    tx = tx,
                    mediaDeletionOutboxRepository = MediaDeletionOutboxRepositoryI(),
                    auditLog = NoOpSecurityAuditLog,
                    idempotencyEraser = {},
                )
            val vehicleService =
                VehicleServiceI(
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    vehicleAssignmentService = assignmentService,
                    syncService = syncService,
                    imageSanitizer = FakeImageSanitizer(),
                    virusScanner = FakeVirusScanner(),
                    imageStorage = FakeImageStorage(),
                    tx = tx,
                    mediaDeletionOutboxRepository = MediaDeletionOutboxRepositoryI(),
                    vehicleLocationHub = NoOpVehicleLocationHub(),
                )

            withTimeout(60.seconds) {
                coroutineScope {
                    (0 until SHARED_MUTATION_COUNT)
                        .map { index ->
                            async(Dispatchers.IO) {
                                when (index % 3) {
                                    0 -> {
                                        renameCompanyWithOptimisticRetry(
                                            tx = tx,
                                            companyRepository = companyRepository,
                                            companyService = companyService,
                                            adminUserId = setup.memberUserIds[index % 2],
                                            companyId = setup.companyId,
                                            newName = "Sync stress company $index",
                                        )
                                    }

                                    1 -> {
                                        updateVehicleWithOptimisticRetry(
                                            tx = tx,
                                            vehicleRepository = vehicleRepository,
                                            vehicleService = vehicleService,
                                            adminUserId = setup.memberUserIds[index % 2],
                                            companyId = setup.companyId,
                                            vehicleId = setup.vehicleId,
                                            licensePlate = "SYNC-${index.toString().padStart(3, '0')}",
                                        )
                                    }

                                    else -> {
                                        vehicleService
                                            .createVehicle(
                                                adminUserId = setup.memberUserIds[index % 2],
                                                companyId = setup.companyId,
                                                label = "Added vehicle $index",
                                                licensePlate = "NEW-${index.toString().padStart(3, '0')}",
                                            ).fold(
                                                onSuccess = {},
                                                onError = { error -> fail("vehicle creation failed: $error") },
                                            )
                                    }
                                }
                            }
                        }.awaitAll()
                }
            }

            val assignedVendorId = setup.memberUserIds[2]
            assignmentService
                .link(
                    vendorUserId = assignedVendorId,
                    vehicleId = setup.vehicleId,
                    shareLocationWithCustomers = false,
                    expectedCurrentAssignmentId = null,
                ).fold(
                    onSuccess = {},
                    onError = { fail("setup shift failed: $it") },
                )
            assignmentService
                .endActiveAssignment(
                    adminUserId = setup.memberUserIds.first(),
                    vehicleId = setup.vehicleId,
                ).fold(
                    onSuccess = {},
                    onError = { fail("force-end failed: $it") },
                )

            val deviceReads =
                withTimeout(60.seconds) {
                    coroutineScope {
                        setup.memberUserIds
                            .flatMap { userId ->
                                listOf(3, 5).map { pageSize ->
                                    async(Dispatchers.IO) {
                                        DeviceCursorRead(
                                            userId = userId,
                                            events = pullAllPages(syncService, userId, pageSize),
                                        )
                                    }
                                }
                            }.awaitAll()
                    }
                }

            val assignmentAudience = setOf(setup.memberUserIds[0], setup.memberUserIds[1], assignedVendorId)
            assertEquals(FANOUT_MEMBER_COUNT * 2, deviceReads.size)
            setup.memberUserIds.forEach { userId ->
                assertMemberDeviceReads(
                    syncService = syncService,
                    userId = userId,
                    readsForUser = deviceReads.filter { it.userId == userId },
                    seesAssignment = userId in assignmentAudience,
                )
            }

            val eventsByUser =
                deviceReads
                    .groupBy(DeviceCursorRead::userId)
                    .mapValues { (_, reads) ->
                        reads
                            .first()
                            .events
                            .map(SyncEvent::id)
                            .toSet()
                    }
            val outboxReferences =
                tx.transactional {
                    SyncHintOutboxTable
                        .selectAll()
                        .map { row ->
                            OutboxReference(
                                userId = row[SyncHintOutboxTable.userId],
                                eventId = row[SyncHintOutboxTable.eventId],
                                target = row[SyncHintOutboxTable.target],
                            )
                        }
                }
            val expectedEventCount =
                FANOUT_MEMBER_COUNT * SHARED_MUTATION_COUNT + assignmentAudience.size * 2
            assertEquals(expectedEventCount * deliveryTargets.size, outboxReferences.size)
            assertTrue(
                outboxReferences.all { reference ->
                    reference.userId in setup.memberUserIds &&
                        reference.eventId in eventsByUser.getValue(reference.userId) &&
                        reference.target in deliveryTargets
                },
                "every outbound hint must be scoped to a member and a committed event visible to that member",
            )
            assertTrue(outboxReferences.none { it.userId == setup.outsiderUserId })
            assertTrue(
                outboxReferences
                    .groupingBy { it.userId to it.eventId }
                    .eachCount()
                    .values
                    .all { it == deliveryTargets.size },
                "each committed change batch should have one job per configured transport",
            )

            assertTrue(
                syncService.changesSince(userId = setup.outsiderUserId, cursor = 0, limit = null).events.isEmpty(),
            )
        }
    }

    private suspend fun renameCompanyWithOptimisticRetry(
        tx: TransactionalRunner,
        companyRepository: CompanyRepositoryI,
        companyService: CompanyServiceI,
        adminUserId: Long,
        companyId: Long,
        newName: String,
    ) {
        while (true) {
            val version = tx.transactional { companyRepository.findById(companyId)!!.version }
            val result =
                companyService.renameCompany(
                    adminUserId = adminUserId,
                    companyId = companyId,
                    newName = newName,
                    expectedVersion = version,
                )
            when (result) {
                is AppResult.Success -> {
                    return
                }

                is AppResult.Error -> {
                    check(result.errorType == CompanyError.PRECONDITION_FAILED) {
                        "company rename failed: ${result.errorType}"
                    }
                }
            }
        }
    }

    private suspend fun updateVehicleWithOptimisticRetry(
        tx: TransactionalRunner,
        vehicleRepository: VehicleRepositoryI,
        vehicleService: VehicleServiceI,
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        licensePlate: String,
    ) {
        while (true) {
            val version = tx.transactional { vehicleRepository.findById(vehicleId)!!.version }
            val result =
                vehicleService.updateVehicle(
                    adminUserId = adminUserId,
                    companyId = companyId,
                    vehicleId = vehicleId,
                    update = VehicleUpdate(licensePlate = PatchField.Value(licensePlate)),
                    expectedVersion = version,
                )
            when (result) {
                is AppResult.Success -> {
                    return
                }

                is AppResult.Error -> {
                    check(result.errorType == VehicleError.PRECONDITION_FAILED) {
                        "vehicle update failed: ${result.errorType}"
                    }
                }
            }
        }
    }

    private suspend fun assertMemberDeviceReads(
        syncService: SyncServiceI,
        userId: Long,
        readsForUser: List<DeviceCursorRead>,
        seesAssignment: Boolean,
    ) {
        assertEquals(2, readsForUser.size)
        val firstDeviceEvents = readsForUser.first().events
        val secondDeviceEvents = readsForUser.last().events
        assertEquals(firstDeviceEvents.map(SyncEvent::id), secondDeviceEvents.map(SyncEvent::id))
        val expectedTotal = SHARED_MUTATION_COUNT + if (seesAssignment) 2 else 0
        assertEquals(expectedTotal, firstDeviceEvents.size)
        val expectedByType =
            buildMap {
                put(SyncEntityType.COMPANY, SHARED_MUTATION_COUNT / 3)
                put(SyncEntityType.VEHICLE, SHARED_MUTATION_COUNT / 3 * 2)
                if (seesAssignment) {
                    put(SyncEntityType.VEHICLE_ASSIGNMENT, 2)
                }
            }
        assertEquals(
            expectedByType,
            firstDeviceEvents.groupingBy { event -> checkNotNull(event.entityType) }.eachCount(),
        )
        assertTrue(firstDeviceEvents.all { it.operation == SyncOperation.UPSERT })
        assertTrue(firstDeviceEvents.all { it.userId == userId })
        assertEquals(
            firstDeviceEvents.last().id,
            syncService.changesSince(userId, firstDeviceEvents.last().id, limit = 3).nextCursor,
        )
    }

    private suspend fun pullAllPages(
        syncService: SyncServiceI,
        userId: Long,
        pageSize: Int,
    ): List<SyncEvent> {
        var cursor = 0L
        val events = mutableListOf<SyncEvent>()
        while (true) {
            val page = syncService.changesSince(userId = userId, cursor = cursor, limit = pageSize)
            if (page.events.isEmpty()) {
                assertEquals(cursor, page.nextCursor)
                return events
            }

            assertEquals(page.events.last().id, page.nextCursor)
            assertTrue(page.events.all { it.userId == userId })
            assertTrue(page.events.zipWithNext().all { (first, second) -> first.id < second.id })
            events += page.events
            cursor = page.nextCursor
            if (page.events.size < pageSize) return events
        }
    }
}
