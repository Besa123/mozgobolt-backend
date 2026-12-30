/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.data.repository.CompanyMembershipRepositoryI
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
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
import com.mozgobolt.feature.user.data.database.RefreshTokensTable
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.domain.model.AccountDeletionError
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleAssignment.service.VehicleAssignmentServiceI
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationHistoryOutboxRepositoryI
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationRepositoryI
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.service.H3CellIndexer
import com.mozgobolt.feature.vehicleTracking.service.InMemoryVehicleLocationHub
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class UserAccountDeletionRealDatabaseTest {
    private val passwordService =
        object : PasswordService {
            override suspend fun hashPassword(password: String): String = "hashed:$password"

            override suspend fun verifyPassword(
                password: String,
                hash: String,
            ): Boolean = hash == hashPassword(password)
        }

    @Test
    fun `account deletion cascades user data and clears active vendor from live map after commit`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val userRepository = UserRepositoryI()
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val locationHub = InMemoryVehicleLocationHub(H3CellIndexer())
            val syncService = SyncServiceI(SyncRepositoryI(), tx, SyncHintOutboxRepositoryI())
            val (userId, companyId, assignmentId) =
                tx.transactional {
                    val user =
                        checkNotNull(
                            userRepository.createUser(
                                email = "delete-account@example.test",
                                password = passwordService.hashPassword("current passphrase"),
                                name = "Account Owner",
                                role = UserRole.VENDOR,
                            ),
                        )
                    val company =
                        companyRepository.create(
                            "Account deletion company",
                            SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    membershipRepository.addIfAbsent(company.id, user.id, CompanyRole.ADMIN)
                    membershipRepository.addIfAbsent(company.id, 2, CompanyRole.ADMIN)
                    val vehicle =
                        checkNotNull(
                            vehicleRepository.create(
                                companyId = company.id,
                                label = "Active vehicle",
                                licensePlate = "DELETE-ACCOUNT",
                            ),
                        )
                    val assignment =
                        checkNotNull(
                            assignmentRepository.startAssignment(
                                vehicleId = vehicle.id,
                                vendorUserId = user.id,
                                startedAt = Instant.now(),
                            ),
                        )
                    val indexer = H3CellIndexer()
                    locationHub.publish(
                        VehicleLocationUpdate(
                            vehicleId = vehicle.id,
                            vendorUserId = user.id,
                            latitude = 47.4979,
                            longitude = 19.0402,
                            recordedAt = Instant.now(),
                            cellId = indexer.cellFor(47.4979, 19.0402),
                            assignmentId = assignment.id,
                        ),
                    )
                    Triple(user.id, company.id, assignment.id)
                }
            val assignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = assignmentRepository,
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = locationHub,
                    tx = tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val accountDeletionSyncChangePlanner =
                AccountDeletionSyncChangePlannerI(
                    membershipRepository = membershipRepository,
                    vehicleAssignmentRepository = assignmentRepository,
                    vehicleRepository = vehicleRepository,
                )
            val sessionService =
                testUserSessionService(
                    userRepository = userRepository,
                    passwordService = passwordService,
                    vehicleAssignmentSessionTerminator = assignmentService,
                    accountDeletionSyncChangePlanner = accountDeletionSyncChangePlanner::plan,
                    syncService = syncService,
                    tx = tx,
                )
            tx.transactional {
                val expiresAt = userRepository.currentDatabaseTime().plusSeconds(3600)
                userRepository.saveRefreshToken(
                    userId,
                    "stored-refresh-token-hash",
                    "account-family",
                    tokenExpiresAt = expiresAt,
                    familyExpiresAt = expiresAt,
                )
            }
            val activeAssignment = tx.transactional { assignmentRepository.findActiveForVendor(userId) }
            val vehicleId = checkNotNull(activeAssignment).vehicleId

            sessionService.deleteAccount(userId, "current passphrase").fold(
                onSuccess = {},
                onError = { fail("expected deletion to succeed but got $it") },
            )

            assertNull(tx.transactional { userRepository.findUserById(userId) })
            assertNull(tx.transactional { assignmentRepository.findActiveForVendor(userId) })
            assertEquals(
                0L,
                tx.transactional {
                    VehicleAssignmentsTable
                        .selectAll()
                        .where { VehicleAssignmentsTable.vendorUserId eq userId }
                        .count()
                },
            )
            assertNull(locationHub.lastKnownLocation(vehicleId))
            assertEquals(
                com.mozgobolt.feature.user.domain.model.TokenValidationResult.NotFound,
                tx.transactional {
                    userRepository.validateAndRevokeRefreshToken(userId, "stored-refresh-token-hash")
                },
            )
            val memberSyncChanges = syncService.changesSince(userId = 2, cursor = 0, limit = null).events
            assertEquals(
                setOf(
                    Triple(SyncEntityType.COMPANY_MEMBERSHIP, companyId, SyncOperation.DELETE),
                    Triple(SyncEntityType.VEHICLE_ASSIGNMENT, assignmentId, SyncOperation.DELETE),
                ),
                memberSyncChanges
                    .map { event -> Triple(event.entityType, event.entityId, event.operation) }
                    .toSet(),
            )
            assertTrue(syncService.changesSince(userId = userId, cursor = 0, limit = null).events.isEmpty())
        }
    }

    @Test
    fun `account deletion and sync tombstones roll back together if sync persistence fails`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val userRepository = UserRepositoryI()
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val syncService = SyncServiceI(SyncRepositoryI(), tx, SyncHintOutboxRepositoryI())
            val locationHub = InMemoryVehicleLocationHub(H3CellIndexer())
            val (userId, vehicleId) =
                tx.transactional {
                    val user =
                        checkNotNull(
                            userRepository.createUser(
                                email = "rollback-delete@example.test",
                                password = passwordService.hashPassword("current passphrase"),
                                name = "Account Owner",
                                role = UserRole.VENDOR,
                            ),
                        )
                    val company =
                        companyRepository.create(
                            "Rollback company",
                            SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    membershipRepository.addIfAbsent(company.id, user.id, CompanyRole.ADMIN)
                    membershipRepository.addIfAbsent(company.id, 2, CompanyRole.ADMIN)
                    val vehicle =
                        checkNotNull(
                            vehicleRepository.create(
                                companyId = company.id,
                                label = "Rollback vehicle",
                                licensePlate = "ROLLBACK-DELETE",
                            ),
                        )
                    val assignment =
                        checkNotNull(
                            assignmentRepository.startAssignment(
                                vehicleId = vehicle.id,
                                vendorUserId = user.id,
                                startedAt = Instant.now(),
                            ),
                        )
                    locationHub.publish(
                        VehicleLocationUpdate(
                            vehicleId = vehicle.id,
                            vendorUserId = user.id,
                            latitude = 47.4979,
                            longitude = 19.0402,
                            recordedAt = Instant.now(),
                            cellId = H3CellIndexer().cellFor(47.4979, 19.0402),
                            assignmentId = assignment.id,
                        ),
                    )
                    user.id to vehicle.id
                }
            val assignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = assignmentRepository,
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = locationHub,
                    tx = tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val failingSyncService =
                object : SyncService by syncService {
                    override suspend fun recordChanges(changes: List<SyncChange>) {
                        syncService.recordChanges(changes)
                        error("simulated sync persistence failure after writing tombstones")
                    }
                }
            val sessionService =
                testUserSessionService(
                    userRepository = userRepository,
                    passwordService = passwordService,
                    vehicleAssignmentSessionTerminator = assignmentService,
                    accountDeletionSyncChangePlanner =
                        AccountDeletionSyncChangePlannerI(
                            membershipRepository = membershipRepository,
                            vehicleAssignmentRepository = assignmentRepository,
                            vehicleRepository = vehicleRepository,
                        )::plan,
                    syncService = failingSyncService,
                    tx = tx,
                )
            tx.transactional {
                val expiresAt = userRepository.currentDatabaseTime().plusSeconds(3600)
                userRepository.saveRefreshToken(
                    userId,
                    "rollback-refresh-token-hash",
                    "rollback-family",
                    tokenExpiresAt = expiresAt,
                    familyExpiresAt = expiresAt,
                )
            }

            val failure =
                assertNotNull(
                    try {
                        sessionService.deleteAccount(userId, "current passphrase")
                        null
                    } catch (caught: IllegalStateException) {
                        caught
                    },
                )
            assertEquals(
                "simulated sync persistence failure after writing tombstones",
                failure.message,
            )
            assertNotNull(tx.transactional { userRepository.findUserById(userId) })
            assertNotNull(tx.transactional { assignmentRepository.findActiveForVendor(userId) })
            assertFalse(
                tx.transactional {
                    RefreshTokensTable
                        .selectAll()
                        .where { RefreshTokensTable.userId eq userId }
                        .single()[RefreshTokensTable.isRevoked]
                },
            )
            assertTrue(syncService.changesSince(userId = 2, cursor = 0, limit = null).events.isEmpty())
            assertNotNull(locationHub.lastKnownLocation(vehicleId))
        }
    }

    @Test
    fun `account deletion is rejected atomically when the user is a company's last admin`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val userRepository = UserRepositoryI()
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val syncService = SyncServiceI(SyncRepositoryI(), tx, SyncHintOutboxRepositoryI())
            val (userId, companyId) =
                tx.transactional {
                    val user =
                        checkNotNull(
                            userRepository.createUser(
                                email = "last-admin-delete@example.test",
                                password = passwordService.hashPassword("current passphrase"),
                                name = "Last Admin",
                                role = UserRole.VENDOR,
                            ),
                        )
                    val company =
                        companyRepository.create(
                            "Last admin company",
                            SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    membershipRepository.addIfAbsent(company.id, user.id, CompanyRole.ADMIN)
                    membershipRepository.addIfAbsent(company.id, 2, CompanyRole.MEMBER)
                    user.id to company.id
                }
            val accountDeletionSyncChangePlanner =
                AccountDeletionSyncChangePlannerI(
                    membershipRepository = membershipRepository,
                    vehicleAssignmentRepository = assignmentRepository,
                    vehicleRepository = vehicleRepository,
                )
            val sessionService =
                testUserSessionService(
                    userRepository = userRepository,
                    passwordService = passwordService,
                    vehicleAssignmentSessionTerminator =
                        VehicleAssignmentServiceI(
                            vehicleAssignmentRepository = assignmentRepository,
                            companyRepository = companyRepository,
                            vehicleRepository = vehicleRepository,
                            membershipRepository = membershipRepository,
                            syncService = FakeSyncService(),
                            hub = InMemoryVehicleLocationHub(H3CellIndexer()),
                            tx = tx,
                            vehicleLocationRepository = VehicleLocationRepositoryI(),
                            vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                        ),
                    accountDeletionSyncChangePlanner = accountDeletionSyncChangePlanner::plan,
                    syncService = syncService,
                    tx = tx,
                )
            tx.transactional {
                val expiresAt = userRepository.currentDatabaseTime().plusSeconds(3600)
                userRepository.saveRefreshToken(
                    userId,
                    "last-admin-refresh-token-hash",
                    "last-admin-family",
                    tokenExpiresAt = expiresAt,
                    familyExpiresAt = expiresAt,
                )
            }

            sessionService.deleteAccount(userId, "current passphrase").fold(
                onSuccess = { fail("last company admin must transfer admin first") },
                onError = { assertEquals(AccountDeletionError.LAST_COMPANY_ADMIN, it) },
            )

            assertNotNull(tx.transactional { userRepository.findUserById(userId) })
            assertEquals(1, tx.transactional { membershipRepository.countAdmins(companyId) })
            assertFalse(
                tx.transactional {
                    RefreshTokensTable
                        .selectAll()
                        .where { RefreshTokensTable.userId eq userId }
                        .single()[RefreshTokensTable.isRevoked]
                },
            )
            assertTrue(syncService.changesSince(userId = 2, cursor = 0, limit = null).events.isEmpty())
        }
    }
}
