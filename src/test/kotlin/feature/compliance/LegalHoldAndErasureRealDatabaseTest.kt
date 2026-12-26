/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance

import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.database.InstantTimestamptzColumnType
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.data.repository.CompanyMembershipRepositoryI
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.compliance.data.database.ErasureTombstoneLedgerTable
import com.mozgobolt.feature.compliance.data.database.LegalDocumentVersionsTable
import com.mozgobolt.feature.compliance.data.database.LegalHoldRecordsTable
import com.mozgobolt.feature.compliance.data.database.UserPolicyAcknowledgementsTable
import com.mozgobolt.feature.compliance.data.repository.LegalHoldRepositoryI
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentType
import com.mozgobolt.feature.compliance.domain.model.LegalHoldType
import com.mozgobolt.feature.deviceInstallation.data.database.DeviceInstallationsTable
import com.mozgobolt.feature.deviceInstallation.data.repository.DeviceInstallationRepositoryI
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.deviceInstallation.service.DeviceInstallationRetentionPurger
import com.mozgobolt.feature.moderation.data.database.ContentReportsTable
import com.mozgobolt.feature.moderation.domain.model.ContentReportStatus
import com.mozgobolt.feature.moderation.domain.model.ModerationTargetType
import com.mozgobolt.feature.moderation.domain.model.ModerationTrack
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.domain.model.AccountDeletionError
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.service.UserSessionServiceI
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import com.mozgobolt.feature.vehicleAssignment.service.VehicleAssignmentServiceI
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationsTable
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationHistoryOutboxRepositoryI
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationRepositoryI
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationPartitionManager
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.service.VehicleLocationRetentionPurger
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.toJavaDuration

class LegalHoldAndErasureRealDatabaseTest {
    private val passwordService =
        object : PasswordService {
            override suspend fun hashPassword(password: String): String = "hashed:$password"

            override suspend fun verifyPassword(
                password: String,
                hash: String,
            ): Boolean = hash == hashPassword(password)
        }

    private fun newTokenManager(): JwtTokenManager =
        JwtTokenManager(
            secret = UUID.randomUUID().toString(),
            audience = "test-audience",
            issuer = "test-issuer",
            tokenHashKey = UUID.randomUUID().toString(),
        )

    private fun assertSqlState(
        failure: Throwable,
        expectedSqlState: String,
    ) {
        assertTrue(
            generateSequence<Throwable>(failure) { it.cause }
                .filterIsInstance<SQLException>()
                .any { it.sqlState == expectedSqlState },
            "Expected PostgreSQL SQLSTATE $expectedSqlState",
        )
    }

    @Test
    fun `V4 legal_hold_records filters released or expired holds and erasure_tombstone_ledger is append-only`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val tokenManager = newTokenManager()
            val legalHoldRepository = LegalHoldRepositoryI(tokenManager = tokenManager, tx = tx)
            val now = tx.transactional { UserRepositoryI().currentDatabaseTime() }

            val activeHoldId =
                tx.transactional {
                    LegalHoldRecordsTable.insertAndGetId {
                        it[holdType] = LegalHoldType.NAIH_CONTESTED
                        it[subjectUserId] = 1L
                        it[referenceId] = "NAIH-2026-001"
                        it[holdExpiresAt] = now.plusSeconds(3_600)
                        it[createdAt] = now
                        it[releasedAt] = null
                    }.value
                }
            tx.transactional {
                LegalHoldRecordsTable.insert {
                    it[holdType] = LegalHoldType.DSAR_SNAPSHOT_HOLD
                    it[subjectUserId] = 2L
                    it[referenceId] = "EXPIRED-HOLD"
                    it[holdExpiresAt] = now.minusSeconds(60)
                    it[createdAt] = now.minusSeconds(120)
                    it[releasedAt] = null
                }
            }

            assertTrue(legalHoldRepository.hasActiveHoldForUser(1L))
            assertFalse(legalHoldRepository.hasActiveHoldForUser(2L))
            assertEquals(setOf(1L), legalHoldRepository.findActiveHeldUserIds())
            assertTrue(legalHoldRepository.hasAnyActiveHold())

            tx.transactional {
                LegalHoldRecordsTable.update(where = { LegalHoldRecordsTable.id eq activeHoldId }) {
                    it[releasedAt] = now
                }
            }

            assertFalse(legalHoldRepository.hasActiveHoldForUser(1L))
            assertEquals(emptySet(), legalHoldRepository.findActiveHeldUserIds())
            assertFalse(legalHoldRepository.hasAnyActiveHold())

            legalHoldRepository.recordUserErasure(userId = 1L, erasedAt = now)
            val tombstones =
                tx.transactional {
                    ErasureTombstoneLedgerTable.selectAll().toList()
                }
            assertEquals(1, tombstones.size)
            val storedHmac = tombstones.single()[ErasureTombstoneLedgerTable.subjectHmacId]
            assertEquals(64, storedHmac.length)
            assertNotEquals("1", storedHmac)
            assertEquals(tokenManager.hashTokenForStorage("erasure-user:1"), storedHmac)

            val updateFailure =
                assertFails {
                    tx.transactional {
                        ErasureTombstoneLedgerTable.update {
                            it[subjectHmacId] = "0".repeat(64)
                        }
                    }
                }
            assertSqlState(updateFailure, "42501")

            val tombstoneId = tombstones.single()[ErasureTombstoneLedgerTable.id].value
            val deleteFailure =
                assertFails {
                    tx.transactional {
                        ErasureTombstoneLedgerTable.deleteWhere {
                            ErasureTombstoneLedgerTable.id eq tombstoneId
                        }
                    }
                }
            assertSqlState(deleteFailure, "42501")
        }
    }

    @Test
    fun `deleteAccount is blocked by active legal hold and records tombstone once released`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val userRepository = UserRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val tokenManager = newTokenManager()
            val legalHoldRepository = LegalHoldRepositoryI(tokenManager = tokenManager, tx = tx)
            val runtimePassword = UUID.randomUUID().toString()
            val user =
                tx.transactional {
                    checkNotNull(
                        userRepository.createUser(
                            email = "legal-hold-delete-${UUID.randomUUID()}@example.invalid",
                            password = passwordService.hashPassword(runtimePassword),
                            name = "Held Driver",
                            role = UserRole.VENDOR,
                        ),
                    )
                }
            val now = tx.transactional { userRepository.currentDatabaseTime() }
            val holdId =
                tx.transactional {
                    LegalHoldRecordsTable.insertAndGetId {
                        it[holdType] = LegalHoldType.CRIMINAL_OR_COURT_HOLD
                        it[subjectUserId] = user.id
                        it[referenceId] = "COURT-2026-42"
                        it[createdAt] = now
                    }.value
                }

            val vehicleAssignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = assignmentRepository,
                    companyRepository = CompanyRepositoryI(),
                    vehicleRepository = VehicleRepositoryI(),
                    membershipRepository = CompanyMembershipRepositoryI(),
                    syncService = FakeSyncService(),
                    hub = NoOpVehicleLocationHub(),
                    tx = tx,
                )
            val sessionService =
                UserSessionServiceI(
                    userRepository = userRepository,
                    passwordService = passwordService,
                    vehicleAssignmentSessionTerminator = vehicleAssignmentService,
                    accountDeletionSyncChangePlanner = { emptyList() },
                    syncService = FakeSyncService(),
                    tx = tx,
                    legalHoldChecker = legalHoldRepository,
                    erasureTombstoneRecorder = legalHoldRepository,
                )

            val blockedResult = sessionService.deleteAccount(user.id, runtimePassword)
            assertEquals(AppResult.Error(AccountDeletionError.LEGAL_HOLD_ACTIVE), blockedResult)
            assertNotNull(tx.transactional { userRepository.findUserById(user.id) })
            assertEquals(0L, tx.transactional { ErasureTombstoneLedgerTable.selectAll().count() })

            tx.transactional {
                LegalHoldRecordsTable.update(where = { LegalHoldRecordsTable.id eq holdId }) {
                    it[releasedAt] = now.plusSeconds(10)
                }
            }

            val allowedResult = sessionService.deleteAccount(user.id, runtimePassword)
            assertIs<AppResult.Success<Unit>>(allowedResult)
            assertNull(tx.transactional { userRepository.findUserById(user.id) })
            assertEquals(1L, tx.transactional { ErasureTombstoneLedgerTable.selectAll().count() })
        }
    }

    @Test
    fun `VehicleLocationRetentionPurger respects legal holds and 72h operational TTL`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val tokenManager = newTokenManager()
            val legalHoldRepository = LegalHoldRepositoryI(tokenManager = tokenManager, tx = tx)
            val locationRepository = VehicleLocationRepositoryI()
            val outboxRepository = VehicleLocationHistoryOutboxRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()

            val databaseNow = tx.transactional { outboxRepository.currentDatabaseTime() }
            val expiredEndedAt = databaseNow.minus(73.hours.toJavaDuration())
            val within72hEndedAt = databaseNow.minus(71.hours.toJavaDuration())

            val vehicleId =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Hold Purge Co",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    VehicleRepositoryI().create(company.id, "Hold Truck", "HOLD-72H")!!.id
                }

            val (heldAssignmentId, unheldExpiredAssignmentId, freshAssignmentId) =
                tx.transactional {
                    val held = assignmentRepository.startAssignment(vehicleId, 1L, expiredEndedAt)!!
                    assignmentRepository.endAssignment(held.id, expiredEndedAt)
                    val expired = assignmentRepository.startAssignment(vehicleId, 2L, expiredEndedAt)!!
                    assignmentRepository.endAssignment(expired.id, expiredEndedAt)
                    val fresh = assignmentRepository.startAssignment(vehicleId, 2L, within72hEndedAt)!!
                    assignmentRepository.endAssignment(fresh.id, within72hEndedAt)
                    Triple(held.id, expired.id, fresh.id)
                }

            tx.transactional {
                listOf(expiredEndedAt, within72hEndedAt).forEach { ts ->
                    TransactionManager.current().exec(
                        stmt = "SELECT ensure_vehicle_locations_partition_for(?)",
                        args = listOf(InstantTimestamptzColumnType() to ts),
                        explicitStatementType = StatementType.SELECT,
                    ) { rs -> rs.next() }
                }
                locationRepository.insertAll(
                    listOf(
                        VehicleLocationUpdate(
                            vehicleId = vehicleId,
                            vendorUserId = 1L,
                            assignmentId = heldAssignmentId,
                            latitude = 47.5,
                            longitude = 19.0,
                            recordedAt = expiredEndedAt,
                            receivedAt = expiredEndedAt,
                            cellId = CellId("891e204088fffff"),
                            idempotencyKey = UUID.randomUUID(),
                        ),
                        VehicleLocationUpdate(
                            vehicleId = vehicleId,
                            vendorUserId = 2L,
                            assignmentId = unheldExpiredAssignmentId,
                            latitude = 47.5,
                            longitude = 19.0,
                            recordedAt = expiredEndedAt,
                            receivedAt = expiredEndedAt,
                            cellId = CellId("891e204088fffff"),
                            idempotencyKey = UUID.randomUUID(),
                        ),
                        VehicleLocationUpdate(
                            vehicleId = vehicleId,
                            vendorUserId = 2L,
                            assignmentId = freshAssignmentId,
                            latitude = 47.5,
                            longitude = 19.0,
                            recordedAt = within72hEndedAt,
                            receivedAt = within72hEndedAt,
                            cellId = CellId("891e204088fffff"),
                            idempotencyKey = UUID.randomUUID(),
                        ),
                    ),
                )
            }

            val holdId =
                tx.transactional {
                    LegalHoldRecordsTable.insertAndGetId {
                        it[holdType] = LegalHoldType.ART_17_3_E_CLAIM
                        it[subjectUserId] = 1L
                        it[referenceId] = "CLAIM-1"
                        it[createdAt] = databaseNow
                    }.value
                }

            var partitionDrops = 0
            val partitionManager =
                object : VehicleLocationPartitionManager {
                    override suspend fun ensurePartitions(anchor: Instant?): Int = 0

                    override suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String> {
                        partitionDrops++
                        return emptyList()
                    }
                }
            val backgroundScope = ApplicationBackgroundScope()
            val purger =
                VehicleLocationRetentionPurger(
                    repository = locationRepository,
                    outbox = outboxRepository,
                    tx = tx,
                    backgroundScope = backgroundScope,
                    partitionManager = partitionManager,
                    legalHoldChecker = legalHoldRepository,
                )

            try {
                // Only unheldExpiredAssignmentId (> 72h) is purged; held & fresh survive.
                assertEquals(1, purger.purge())
                assertEquals(0, partitionDrops)
                assertEquals(
                    2L,
                    tx.transactional { VehicleLocationsTable.selectAll().count() },
                )

                tx.transactional {
                    LegalHoldRecordsTable.update(where = { LegalHoldRecordsTable.id eq holdId }) {
                        it[releasedAt] = databaseNow
                    }
                }
                assertEquals(1, purger.purge())
                assertEquals(1, partitionDrops)
                assertEquals(
                    1L,
                    tx.transactional { VehicleLocationsTable.selectAll().count() },
                )
            } finally {
                backgroundScope.cancel()
            }
        }
    }

    @Test
    fun `DeviceInstallationRetentionPurger deletes idle installations while skipping held users`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val tokenManager = newTokenManager()
            val legalHoldRepository = LegalHoldRepositoryI(tokenManager = tokenManager, tx = tx)
            val deviceRepo = DeviceInstallationRepositoryI(installationHashKey = UUID.randomUUID().toString())
            val now = tx.transactional { deviceRepo.currentDatabaseTime() }
            val idleTime = now.minus(91.days.toJavaDuration())

            tx.transactional {
                deviceRepo.register(1L, "held-device", DevicePlatform.ANDROID, idleTime)
                deviceRepo.register(2L, "idle-device", DevicePlatform.IOS, idleTime)
                deviceRepo.register(2L, "active-device", DevicePlatform.ANDROID, now.minus(10.days.toJavaDuration()))
                LegalHoldRecordsTable.insert {
                    it[holdType] = LegalHoldType.NAIH_CONTESTED
                    it[subjectUserId] = 1L
                    it[referenceId] = "DEV-HOLD"
                    it[createdAt] = now
                }
            }

            val backgroundScope = ApplicationBackgroundScope()
            val purger =
                DeviceInstallationRetentionPurger(
                    repository = deviceRepo,
                    tx = tx,
                    backgroundScope = backgroundScope,
                    legalHoldChecker = legalHoldRepository,
                )

            try {
                assertEquals(1, purger.purge())
                val remainingInstallationIds =
                    tx.transactional {
                        DeviceInstallationsTable
                            .selectAll()
                            .map { it[DeviceInstallationsTable.installationId] }
                            .toSet()
                    }
                assertEquals(setOf("held-device", "active-device"), remainingInstallationIds)
            } finally {
                backgroundScope.cancel()
            }
        }
    }

    @Test
    fun `shift end persists Mt 134 shiftDurationSeconds and handover wipe preserves summary while respecting holds`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val tokenManager = newTokenManager()
            val legalHoldRepository = LegalHoldRepositoryI(tokenManager = tokenManager, tx = tx)
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val locationRepository = VehicleLocationRepositoryI()
            val outboxRepository = VehicleLocationHistoryOutboxRepositoryI()
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()

            val (companyId, vehicleId) =
                tx.transactional {
                    val company =
                        companyRepository.create(
                            name = "Shift Summary Co",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    membershipRepository.addIfAbsent(company.id, 1L, CompanyRole.MEMBER)
                    company.id to vehicleRepository.create(company.id, "Summary Van", "SHIFT-134")!!.id
                }
            val service =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = assignmentRepository,
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = NoOpVehicleLocationHub(),
                    tx = tx,
                    legalHoldChecker = legalHoldRepository,
                    vehicleLocationRepository = locationRepository,
                    vehicleLocationHistoryOutboxRepository = outboxRepository,
                )

            val now = tx.transactional { assignmentRepository.currentDatabaseTime() }
            val startedAt = now.minusSeconds(60)
            val assignment =
                tx.transactional {
                    assignmentRepository.startAssignment(vehicleId, 1L, startedAt)!!
                }
            val pauseStart = startedAt.plusSeconds(10)
            tx.transactional {
                assignmentRepository.pauseActiveAssignment(assignment.id, companyId, pauseStart)
                assignmentRepository.resumeActiveAssignment(assignment.id, pauseStart.plusSeconds(15))
                TransactionManager.current().exec(
                    stmt = "SELECT ensure_vehicle_locations_partition_for(?)",
                    args = listOf(InstantTimestamptzColumnType() to startedAt),
                    explicitStatementType = StatementType.SELECT,
                ) { rs -> rs.next() }
                locationRepository.insertAll(
                    listOf(
                        VehicleLocationUpdate(
                            vehicleId = vehicleId,
                            vendorUserId = 1L,
                            assignmentId = assignment.id,
                            latitude = 47.4979,
                            longitude = 19.0402,
                            recordedAt = startedAt,
                            receivedAt = startedAt,
                            cellId = CellId("891e204088fffff"),
                            idempotencyKey = UUID.randomUUID(),
                        ),
                    ),
                )
            }

            service.unlink(1L, vehicleId).fold(onSuccess = {}, onError = { fail("$it") })
            val ended =
                tx.transactional {
                    VehicleAssignmentsTable
                        .selectAll()
                        .where { VehicleAssignmentsTable.id eq assignment.id }
                        .single()
                }
            val storedDuration = assertNotNull(ended[VehicleAssignmentsTable.shiftDurationSeconds])
            assertTrue(storedDuration in 35L..55L, "Expected ~45s (60s - 15s pause), got $storedDuration")

            val holdId =
                tx.transactional {
                    LegalHoldRecordsTable.insertAndGetId {
                        it[holdType] = LegalHoldType.NAIH_CONTESTED
                        it[subjectUserId] = 1L
                        it[referenceId] = "HANDOVER-HOLD"
                        it[createdAt] = assignment.startedAt
                    }.value
                }
            service.deleteLocationHistory(1L, assignment.id).fold(
                onSuccess = { fail("expected LEGAL_HOLD_ACTIVE") },
                onError = { assertEquals(VehicleAssignmentError.LEGAL_HOLD_ACTIVE, it) },
            )
            assertEquals(1L, tx.transactional { VehicleLocationsTable.selectAll().count() })

            tx.transactional {
                LegalHoldRecordsTable.update(where = { LegalHoldRecordsTable.id eq holdId }) {
                    it[releasedAt] = assignment.startedAt.plusSeconds(60)
                }
            }
            service.deleteLocationHistory(1L, assignment.id).fold(
                onSuccess = {},
                onError = { fail("expected success after hold release, got $it") },
            )
            assertEquals(0L, tx.transactional { VehicleLocationsTable.selectAll().count() })
            assertNotNull(tx.transactional { assignmentRepository.findById(assignment.id) })
        }
    }

    @Test
    fun `company and vehicle legal holds block purge and V8 constraints and triggers enforce compliance invariants`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val tokenManager = newTokenManager()
            val legalHoldRepository = LegalHoldRepositoryI(tokenManager = tokenManager, tx = tx)
            val locationRepository = VehicleLocationRepositoryI()
            val outboxRepository = VehicleLocationHistoryOutboxRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val companyRepository = CompanyRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val now = tx.transactional { outboxRepository.currentDatabaseTime() }
            val expiredEndedAt = now.minus(73.hours.toJavaDuration())

            val (companyId, heldVehicleId, freeVehicleId) =
                tx.transactional {
                    val company =
                        companyRepository.create(
                            name = "V8 Compliance Co",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val heldV = vehicleRepository.create(company.id, "Held Van", "V8-HELD")!!.id
                    val freeV = vehicleRepository.create(company.id, "Free Van", "V8-FREE")!!.id
                    Triple(company.id, heldV, freeV)
                }

            val (heldAssignmentId, freeAssignmentId) =
                tx.transactional {
                    val heldA = assignmentRepository.startAssignment(heldVehicleId, 1L, expiredEndedAt)!!
                    assignmentRepository.endAssignment(heldA.id, expiredEndedAt)
                    val freeA = assignmentRepository.startAssignment(freeVehicleId, 2L, expiredEndedAt)!!
                    assignmentRepository.endAssignment(freeA.id, expiredEndedAt)
                    heldA.id to freeA.id
                }

            tx.transactional {
                TransactionManager.current().exec(
                    stmt = "SELECT ensure_vehicle_locations_partition_for(?)",
                    args = listOf(InstantTimestamptzColumnType() to expiredEndedAt),
                    explicitStatementType = StatementType.SELECT,
                ) { rs -> rs.next() }
                locationRepository.insertAll(
                    listOf(
                        VehicleLocationUpdate(
                            vehicleId = heldVehicleId,
                            vendorUserId = 1L,
                            assignmentId = heldAssignmentId,
                            latitude = 47.5,
                            longitude = 19.0,
                            recordedAt = expiredEndedAt,
                            receivedAt = expiredEndedAt,
                            cellId = CellId("891e204088fffff"),
                            idempotencyKey = UUID.randomUUID(),
                        ),
                        VehicleLocationUpdate(
                            vehicleId = freeVehicleId,
                            vendorUserId = 2L,
                            assignmentId = freeAssignmentId,
                            latitude = 47.5,
                            longitude = 19.0,
                            recordedAt = expiredEndedAt,
                            receivedAt = expiredEndedAt,
                            cellId = CellId("891e204088fffff"),
                            idempotencyKey = UUID.randomUUID(),
                        ),
                    ),
                )
            }

            tx.transactional {
                LegalHoldRecordsTable.insert {
                    it[holdType] = LegalHoldType.CRIMINAL_OR_COURT_HOLD
                    it[LegalHoldRecordsTable.vehicleId] = heldVehicleId
                    it[referenceId] = "VEH-HOLD-1"
                    it[createdAt] = now
                }
            }

            assertTrue(legalHoldRepository.hasActiveHoldForVehicle(heldVehicleId))
            assertFalse(legalHoldRepository.hasActiveHoldForVehicle(freeVehicleId))
            assertEquals(setOf(heldVehicleId), legalHoldRepository.findActiveHeldVehicleIds())

            val backgroundScope = ApplicationBackgroundScope()
            val purger =
                VehicleLocationRetentionPurger(
                    repository = locationRepository,
                    outbox = outboxRepository,
                    tx = tx,
                    backgroundScope = backgroundScope,
                    legalHoldChecker = legalHoldRepository,
                )
            try {
                assertEquals(1, purger.purge())
                val remainingVehicleIds =
                    tx.transactional {
                        VehicleLocationsTable.selectAll().map { it[VehicleLocationsTable.vehicleId] }
                    }
                assertEquals(listOf(heldVehicleId), remainingVehicleIds)
            } finally {
                backgroundScope.cancel()
            }

            // V8 CHECK: legal_hold_records requires at least one target id.
            assertSqlState(
                assertFails {
                    tx.transactional {
                        LegalHoldRecordsTable.insert {
                            it[holdType] = LegalHoldType.NAIH_CONTESTED
                            it[referenceId] = "NO-TARGET"
                            it[createdAt] = now
                        }
                    }
                },
                "23514",
            )

            // V8 CHECK: EKERTV_13_MINOR requires reporter_identity_secret = TRUE.
            assertSqlState(
                assertFails {
                    tx.transactional {
                        ContentReportsTable.insert {
                            it[track] = ModerationTrack.EKERTV_13_MINOR
                            it[targetType] = ModerationTargetType.VEHICLE
                            it[targetId] = freeVehicleId
                            it[reason] = "Minor check"
                            it[exactLocation] = "/api/v1/vehicles/$freeVehicleId"
                            it[isGoodFaithConfirmed] = true
                            it[isReporterIdentitySecret] = false
                            it[submittedAt] = now
                            it[slaDueAt] = now.plusSeconds(3600)
                            it[status] = ContentReportStatus.OPEN
                        }
                    }
                },
                "23514",
            )

            // V8 CHECK: vehicles_quarantine_pair_check rejects mismatched quarantine timestamp/reason.
            assertSqlState(
                assertFails {
                    tx.transactional {
                        VehiclesTable.update(where = { VehiclesTable.id eq freeVehicleId }) {
                            it[quarantinedAt] = now
                            it[quarantineReasonCode] = null
                        }
                    }
                },
                "23514",
            )

            // V8 trigger: user_policy_acknowledgements blocks direct UPDATE/DELETE with 42501,
            // while allowing cascade delete when parent company is deleted.
            val docId =
                tx.transactional {
                    LegalDocumentVersionsTable.insertAndGetId {
                        it[docType] = LegalDocumentType.WORKPLACE_TRACKING_NOTICE
                        it[language] = "hu"
                        it[version] = "v8-test"
                        it[contentSha256] = "f".repeat(64)
                        it[contentText] = "Notice"
                        it[effectiveAt] = now.minusSeconds(60)
                    }.value
                }
            val ackId =
                tx.transactional {
                    UserPolicyAcknowledgementsTable.insertAndGetId {
                        it[userId] = 1L
                        it[UserPolicyAcknowledgementsTable.companyId] = companyId
                        it[actorCapacity] = "EMPLOYEE"
                        it[legalDocumentVersionId] = docId
                        it[noticeSha256] = "f".repeat(64)
                        it[acknowledgedAt] = now
                    }.value
                }
            assertSqlState(
                assertFails {
                    tx.transactional {
                        UserPolicyAcknowledgementsTable.update(
                            where = { UserPolicyAcknowledgementsTable.id eq ackId },
                        ) {
                            it[actorCapacity] = "CONTRACTOR_SOLE_PROPRIETOR"
                        }
                    }
                },
                "42501",
            )
            assertSqlState(
                assertFails {
                    tx.transactional {
                        UserPolicyAcknowledgementsTable.deleteWhere {
                            UserPolicyAcknowledgementsTable.id eq ackId
                        }
                    }
                },
                "42501",
            )
            assertTrue(tx.transactional { companyRepository.delete(companyId) })
            assertEquals(
                0L,
                tx.transactional {
                    UserPolicyAcknowledgementsTable
                        .selectAll()
                        .where { UserPolicyAcknowledgementsTable.id eq ackId }
                        .count()
                },
            )
            assertEquals(0L, tx.transactional { UsersTable.selectAll().where { UsersTable.id eq 999_999L }.count() })
        }
    }
}
