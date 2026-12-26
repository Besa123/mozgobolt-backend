/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.audit

import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.core.domain.audit.SecurityAuditEntry
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditLogPartitionManager
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.withRealDatabaseDataSource
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.compliance.data.database.LegalHoldRecordsTable
import com.mozgobolt.feature.compliance.data.repository.LegalHoldRepositoryI
import com.mozgobolt.feature.compliance.domain.ActiveLegalHoldState
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.NoOpLegalHoldChecker
import com.mozgobolt.feature.compliance.domain.ScopedLegalHolds
import com.mozgobolt.feature.compliance.domain.model.LegalHoldType
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SecurityAuditLogRetentionPurgerRealDatabaseTest {
    @Test
    fun `constructor rejects invalid intervals and start handles partition errors gracefully`() =
        runBlocking {
            val failingManager =
                object : SecurityAuditLogPartitionManager {
                    val ensureCalls = AtomicInteger(0)

                    override suspend fun ensurePartitions(anchor: Instant?): Int {
                        ensureCalls.incrementAndGet()
                        error("simulated partition DDL error")
                    }

                    override suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String> = emptyList()
                }
            val scope = ApplicationBackgroundScope()
            try {
                assertFailsWith<IllegalArgumentException> {
                    SecurityAuditLogRetentionPurger(
                        failingManager,
                        NoopTransactionalRunner(),
                        scope,
                        checkInterval = Duration.ZERO,
                    )
                }
                assertFailsWith<IllegalArgumentException> {
                    SecurityAuditLogRetentionPurger(
                        failingManager,
                        NoopTransactionalRunner(),
                        scope,
                        retentionPeriod = (-1).seconds,
                    )
                }

                val purger =
                    SecurityAuditLogRetentionPurger(
                        partitionManager = failingManager,
                        tx = NoopTransactionalRunner(),
                        backgroundScope = scope,
                        checkInterval = 30.milliseconds,
                        retentionPeriod = 30.days,
                    )
                purger.start()
                purger.start() // idempotent
                repeat(40) {
                    if (failingManager.ensureCalls.get() >= 2) return@repeat
                    delay(20.milliseconds)
                }
                purger.stop()
                assertTrue(failingManager.ensureCalls.get() >= 2)
            } finally {
                scope.cancelAndJoin()
            }
        }

    @Test
    fun `ensures and purges security_audit_log partitions against real PostgreSQL 18`() {
        skipIfNoDocker()
        withRealDatabaseDataSource { _, tx, dataSource ->
            val manager = PostgresSecurityAuditLogPartitionManager(dataSource, Dispatchers.IO)
            val scope = ApplicationBackgroundScope()
            try {
                val purger =
                    SecurityAuditLogRetentionPurger(
                        partitionManager = manager,
                        tx = tx,
                        backgroundScope = scope,
                        checkInterval = 500.milliseconds,
                        retentionPeriod = 365.days,
                    )

                // Routine ensurePartitions + anchored historical partition creation.
                assertTrue(purger.ensurePartitions() >= 0)
                val historicalAnchor = Instant.parse("2020-01-15T00:00:00Z")
                assertTrue(manager.ensurePartitions(historicalAnchor) >= 1)

                // Purge drops the expired 2020-01 monthly partition.
                val dropped = purger.purge()
                assertTrue(
                    dropped.any { name -> "202001" in name },
                    "Expected 202001 partition to be dropped: $dropped",
                )

                // Start/stop loop executes cleanly against real DB.
                purger.start()
                delay(50.milliseconds)
                purger.stop()
            } finally {
                scope.cancelAndJoin()
            }
        }
    }

    @Test
    fun `global hold defers all audit partition drops while scoped hold forwards ScopedLegalHolds`() =
        runBlocking {
            val unscopedDrops = mutableListOf<Instant>()
            val scopedDrops = mutableListOf<Pair<Instant, ScopedLegalHolds>>()
            val manager =
                object : SecurityAuditLogPartitionManager {
                    override suspend fun ensurePartitions(anchor: Instant?): Int = 0

                    override suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String> {
                        unscopedDrops += retentionCutoff
                        return listOf("security_audit_log_p_202001")
                    }

                    override suspend fun dropExpiredPartitions(
                        retentionCutoff: Instant,
                        holdScope: ScopedLegalHolds,
                    ): List<String> {
                        scopedDrops += retentionCutoff to holdScope
                        return listOf("security_audit_log_p_202002")
                    }
                }
            val scope = ApplicationBackgroundScope()
            try {
                var globalStateCalls = 0
                var globalLegacyCalls = 0
                var globalScopeCalls = 0
                val globalHoldChecker =
                    object : LegalHoldChecker by NoOpLegalHoldChecker {
                        override suspend fun hasGlobalActiveHold(): Boolean {
                            globalLegacyCalls++
                            return false
                        }

                        override suspend fun findActiveHoldScope(): ScopedLegalHolds {
                            globalScopeCalls++
                            return ScopedLegalHolds()
                        }

                        override suspend fun findActiveHoldState(): ActiveLegalHoldState {
                            globalStateCalls++
                            return ActiveLegalHoldState.Global
                        }
                    }
                val fixedNow = Instant.parse("2026-12-26T00:00:00Z")
                val globalPurger =
                    SecurityAuditLogRetentionPurger(
                        partitionManager = manager,
                        tx = NoopTransactionalRunner(),
                        backgroundScope = scope,
                        legalHoldChecker = globalHoldChecker,
                        nowProvider = { fixedNow },
                    )
                assertEquals(emptyList(), globalPurger.purge())
                assertEquals(1, globalStateCalls)
                assertEquals(0, globalLegacyCalls)
                assertEquals(0, globalScopeCalls)
                assertEquals(emptyList(), unscopedDrops)
                assertEquals(emptyList(), scopedDrops)

                val expectedScope =
                    ScopedLegalHolds(
                        userIds = setOf(10L),
                        companyIds = setOf(20L),
                        vehicleIds = setOf(30L),
                    )
                var scopedStateCalls = 0
                var scopedLegacyCalls = 0
                var scopedScopeCalls = 0
                val scopedChecker =
                    object : LegalHoldChecker by NoOpLegalHoldChecker {
                        override suspend fun findActiveHoldScope(): ScopedLegalHolds {
                            scopedScopeCalls++
                            return ScopedLegalHolds()
                        }

                        override suspend fun hasGlobalActiveHold(): Boolean {
                            scopedLegacyCalls++
                            return true
                        }

                        override suspend fun findActiveHoldState(): ActiveLegalHoldState {
                            scopedStateCalls++
                            return ActiveLegalHoldState.Scoped(expectedScope)
                        }
                    }
                val scopedPurger =
                    SecurityAuditLogRetentionPurger(
                        partitionManager = manager,
                        tx = NoopTransactionalRunner(),
                        backgroundScope = scope,
                        legalHoldChecker = scopedChecker,
                        nowProvider = { fixedNow },
                    )
                assertEquals(listOf("security_audit_log_p_202002"), scopedPurger.purge())
                assertEquals(1, scopedStateCalls)
                assertEquals(0, scopedLegacyCalls)
                assertEquals(0, scopedScopeCalls)
                assertEquals(emptyList(), unscopedDrops)
                assertEquals(1, scopedDrops.size)
                assertEquals(expectedScope, scopedDrops.single().second)
            } finally {
                scope.cancelAndJoin()
            }
        }

    @Test
    fun `scoped holds skip matching audit partitions while dropping unrelated ones against real PostgreSQL 18`() {
        skipIfNoDocker()
        withRealDatabaseDataSource { _, tx, dataSource ->
            val tokenManager =
                JwtTokenManager(
                    secret = UUID.randomUUID().toString(),
                    audience = "test-audience",
                    issuer = "test-issuer",
                    tokenHashKey = UUID.randomUUID().toString(),
                )
            val legalHoldRepository = LegalHoldRepositoryI(tokenManager = tokenManager, tx = tx)
            val manager = PostgresSecurityAuditLogPartitionManager(dataSource, Dispatchers.IO)
            val auditLog = ExposedSecurityAuditLog()
            val now = tx.transactional { PostgresDatabaseClock.now() }

            val seededFleet =
                tx.transactional {
                    val companyRepo = CompanyRepositoryI()
                    val vehicleRepo = VehicleRepositoryI()
                    val heldCo =
                        companyRepo.create(
                            name = "Audit Held Co",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val freeCo =
                        companyRepo.create(
                            name = "Audit Free Co",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val heldCoVeh = vehicleRepo.create(heldCo.id, "Audit Co Van", "AUD-CO")!!.id
                    val directHeldVeh = vehicleRepo.create(freeCo.id, "Audit Direct Van", "AUD-VH")!!.id
                    Triple(heldCo.id to freeCo.id, heldCoVeh, directHeldVeh)
                }
            val (heldCompanyId, freeCompanyId) = seededFleet.first
            val heldCompanyVehicleId = seededFleet.second
            val heldVehicleId = seededFleet.third

            val monthAnchors =
                listOf(
                    Instant.parse("2020-01-15T00:00:00Z"),
                    Instant.parse("2020-02-15T00:00:00Z"),
                    Instant.parse("2020-03-15T00:00:00Z"),
                    Instant.parse("2020-04-15T00:00:00Z"),
                    Instant.parse("2020-05-15T00:00:00Z"),
                    Instant.parse("2020-06-15T00:00:00Z"),
                    Instant.parse("2020-07-15T00:00:00Z"),
                    Instant.parse("2020-08-15T00:00:00Z"),
                )
            runBlocking {
                monthAnchors.forEach { anchor -> manager.ensurePartitions(anchor) }
            }

            tx.transactional {
                listOf(
                    // 2020-01: held user as actorUserId
                    SecurityAuditEntry(
                        occurredAt = monthAnchors[0],
                        eventType = SecurityAuditEventType.LOGIN_SUCCEEDED,
                        outcome = SecurityAuditOutcome.SUCCEEDED,
                        actorUserId = 1L,
                    ),
                    // 2020-02: held user as targetType=USER with different actor
                    SecurityAuditEntry(
                        occurredAt = monthAnchors[1],
                        eventType = SecurityAuditEventType.ADMIN_ACTION,
                        outcome = SecurityAuditOutcome.SUCCEEDED,
                        actorUserId = 99L,
                        targetType = "USER",
                        targetId = "1",
                    ),
                    // 2020-03: held user as COMPANY_MEMBERSHIP target (<freeCompanyId>:1)
                    SecurityAuditEntry(
                        occurredAt = monthAnchors[2],
                        eventType = SecurityAuditEventType.ROLE_CHANGED,
                        outcome = SecurityAuditOutcome.SUCCEEDED,
                        actorUserId = 99L,
                        targetType = "COMPANY_MEMBERSHIP",
                        targetId = "$freeCompanyId:1",
                    ),
                    // 2020-04: held company as targetType=COMPANY
                    SecurityAuditEntry(
                        occurredAt = monthAnchors[3],
                        eventType = SecurityAuditEventType.ADMIN_ACTION,
                        outcome = SecurityAuditOutcome.SUCCEEDED,
                        actorUserId = 99L,
                        targetType = "COMPANY",
                        targetId = heldCompanyId.toString(),
                    ),
                    // 2020-05: held company as COMPANY_MEMBERSHIP target (<heldCompanyId>:99)
                    SecurityAuditEntry(
                        occurredAt = monthAnchors[4],
                        eventType = SecurityAuditEventType.ROLE_CHANGED,
                        outcome = SecurityAuditOutcome.SUCCEEDED,
                        actorUserId = 99L,
                        targetType = "COMPANY_MEMBERSHIP",
                        targetId = "$heldCompanyId:99",
                    ),
                    // 2020-06: vehicle owned by held company as targetType=VEHICLE
                    SecurityAuditEntry(
                        occurredAt = monthAnchors[5],
                        eventType = SecurityAuditEventType.ADMIN_ACTION,
                        outcome = SecurityAuditOutcome.SUCCEEDED,
                        actorUserId = 99L,
                        targetType = "VEHICLE",
                        targetId = heldCompanyVehicleId.toString(),
                    ),
                    // 2020-07: directly held vehicle as targetType=VEHICLE
                    SecurityAuditEntry(
                        occurredAt = monthAnchors[6],
                        eventType = SecurityAuditEventType.ADMIN_ACTION,
                        outcome = SecurityAuditOutcome.SUCCEEDED,
                        actorUserId = 99L,
                        targetType = "VEHICLE",
                        targetId = heldVehicleId.toString(),
                    ),
                    // 2020-08: unrelated user/company (expired hold on user 2 must NOT protect this)
                    SecurityAuditEntry(
                        occurredAt = monthAnchors[7],
                        eventType = SecurityAuditEventType.LOGIN_SUCCEEDED,
                        outcome = SecurityAuditOutcome.SUCCEEDED,
                        actorUserId = 2L,
                        targetType = "USER",
                        targetId = "2",
                    ),
                ).forEach(auditLog::appendInCurrentTransaction)
            }

            val userHoldId =
                tx.transactional {
                    LegalHoldRecordsTable.insertAndGetId {
                        it[holdType] = LegalHoldType.NAIH_CONTESTED
                        it[subjectUserId] = 1L
                        it[referenceId] = "AUD-USER-HOLD"
                        it[createdAt] = now
                    }.value
                }
            val companyHoldId =
                tx.transactional {
                    LegalHoldRecordsTable.insertAndGetId {
                        it[holdType] = LegalHoldType.CRIMINAL_OR_COURT_HOLD
                        it[companyId] = heldCompanyId
                        it[referenceId] = "AUD-CO-HOLD"
                        it[createdAt] = now
                    }.value
                }
            val vehicleHoldId =
                tx.transactional {
                    LegalHoldRecordsTable.insertAndGetId {
                        it[holdType] = LegalHoldType.ART_17_3_E_CLAIM
                        it[vehicleId] = heldVehicleId
                        it[referenceId] = "AUD-VEH-HOLD"
                        it[createdAt] = now
                    }.value
                }
            tx.transactional {
                LegalHoldRecordsTable.insert {
                    it[holdType] = LegalHoldType.DSAR_SNAPSHOT_HOLD
                    it[subjectUserId] = 2L
                    it[referenceId] = "AUD-EXPIRED-HOLD"
                    it[holdExpiresAt] = now.minusSeconds(60)
                    it[createdAt] = now.minusSeconds(120)
                }
            }

            val scope = ApplicationBackgroundScope()
            try {
                // Global hold defers all partition drops.
                val globalHoldChecker =
                    object : LegalHoldChecker by legalHoldRepository {
                        override suspend fun hasGlobalActiveHold(): Boolean = true

                        override suspend fun findActiveHoldState(): ActiveLegalHoldState = ActiveLegalHoldState.Global
                    }
                val globalPurger =
                    SecurityAuditLogRetentionPurger(
                        partitionManager = manager,
                        tx = tx,
                        backgroundScope = scope,
                        retentionPeriod = 365.days,
                        legalHoldChecker = globalHoldChecker,
                    )
                assertEquals(emptyList(), runBlocking { globalPurger.purge() })
                assertTrue(tx.transactional { partitionExists("security_audit_log_p_202008") })

                // Scoped holds skip 202001..202007 and drop ONLY unrelated 202008.
                val scopedPurger =
                    SecurityAuditLogRetentionPurger(
                        partitionManager = manager,
                        tx = tx,
                        backgroundScope = scope,
                        retentionPeriod = 365.days,
                        legalHoldChecker = legalHoldRepository,
                    )
                val firstDropped = runBlocking { scopedPurger.purge() }
                assertEquals(listOf("security_audit_log_p_202008"), firstDropped)
                assertFalse(tx.transactional { partitionExists("security_audit_log_p_202008") })
                (1..7).forEach { month ->
                    assertTrue(
                        tx.transactional { partitionExists("security_audit_log_p_20200$month") },
                        "Expected 20200$month partition to remain protected",
                    )
                }

                // Release all holds -> remaining 202001..202007 partitions drop cleanly.
                tx.transactional {
                    LegalHoldRecordsTable.update(where = { LegalHoldRecordsTable.id eq userHoldId }) {
                        it[releasedAt] = now
                    }
                    LegalHoldRecordsTable.update(where = { LegalHoldRecordsTable.id eq companyHoldId }) {
                        it[releasedAt] = now
                    }
                    LegalHoldRecordsTable.update(where = { LegalHoldRecordsTable.id eq vehicleHoldId }) {
                        it[releasedAt] = now
                    }
                }
                val afterReleaseDropped = runBlocking { scopedPurger.purge() }
                assertEquals(
                    (1..7).map { month -> "security_audit_log_p_20200$month" },
                    afterReleaseDropped,
                )
            } finally {
                scope.cancelAndJoin()
            }
        }
    }

    private fun partitionExists(partitionName: String): Boolean =
        TransactionManager.current().exec(
            stmt = "SELECT to_regclass(?) IS NOT NULL",
            args = listOf(TextColumnType() to partitionName),
            explicitStatementType = StatementType.SELECT,
        ) { rs ->
            rs.next() && rs.getBoolean(1)
        } == true
}
