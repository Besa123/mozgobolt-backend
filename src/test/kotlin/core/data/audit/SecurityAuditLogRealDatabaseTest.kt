/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.audit

import com.mozgobolt.core.data.audit.database.SecurityAuditLogTable
import com.mozgobolt.core.database.InstantTimestamptzColumnType
import com.mozgobolt.core.domain.audit.SecurityAuditEntry
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.core.observability.AuditRequestContext
import com.mozgobolt.core.observability.AuditSourceIpHasher
import com.mozgobolt.core.observability.withAuditRequestContext
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.core.withRealDatabaseDataSource
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.SQLException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SecurityAuditLogRealDatabaseTest {
    private val auditLog = ExposedSecurityAuditLog()

    @Test
    fun `security_audit_log accepts inserts rejects update and delete and has zero foreign keys`() =
        runBlocking {
            skipIfNoDocker()
            withRealDatabase { db, _ ->
                val requestId = UUID.randomUUID().toString()
                suspendTransaction(db = db) {
                    auditLog.appendInCurrentTransaction(
                        SecurityAuditEntry(
                            occurredAt = Instant.now(),
                            eventType = SecurityAuditEventType.LOGIN_SUCCEEDED,
                            outcome = SecurityAuditOutcome.SUCCEEDED,
                            actorUserId = 42L,
                            actorRole = "BUYER",
                            requestId = requestId,
                            targetType = "USER",
                            targetId = "42",
                            changedFields = listOf("last_login", "last_login", "ok\nfield"),
                        ),
                    )
                }

                val rows =
                    suspendTransaction(db = db) {
                        SecurityAuditLogTable
                            .selectAll()
                            .where { SecurityAuditLogTable.requestId eq requestId }
                            .toList()
                    }
                assertEquals(1, rows.size)
                val insertedId = rows.single()[SecurityAuditLogTable.id].value
                assertEquals("""["last_login","okfield"]""", rows.single()[SecurityAuditLogTable.changedFields])

                val updateError =
                    assertFailsWith<ExposedSQLException> {
                        suspendTransaction(db = db) {
                            SecurityAuditLogTable.update({ SecurityAuditLogTable.id eq insertedId }) {
                                it[reasonCode] = "tampered"
                            }
                        }
                    }
                assertEquals("42501", (updateError.cause as? SQLException)?.sqlState)

                val deleteError =
                    assertFailsWith<ExposedSQLException> {
                        suspendTransaction(db = db) {
                            SecurityAuditLogTable.deleteWhere { SecurityAuditLogTable.id eq insertedId }
                        }
                    }
                assertEquals("42501", (deleteError.cause as? SQLException)?.sqlState)

                val fkCount =
                    suspendTransaction(db = db) {
                        TransactionManager
                            .current()
                            .exec(
                                stmt =
                                    """
                                    SELECT count(*)
                                    FROM pg_constraint
                                    WHERE conrelid = 'security_audit_log'::regclass
                                      AND contype = 'f'
                                    """.trimIndent(),
                                explicitStatementType = StatementType.SELECT,
                            ) { rs -> if (rs.next()) rs.getInt(1) else -1 }
                    }
                assertEquals(0, fkCount)
                assertTrue(insertedId > 0L)
            }
        }

    @Test
    fun `ExposedSecurityAuditLog enriches requestId and sourceIpHash from AuditRequestContext unless overridden`() =
        runBlocking {
            skipIfNoDocker()
            withRealDatabase { db, _ ->
                val ambientRequestId = UUID.randomUUID().toString()
                val overrideRequestId = UUID.randomUUID().toString()
                val hasher = AuditSourceIpHasher(UUID.randomUUID().toString())
                val ambientIpHash = hasher.hash("ip:203.0.113.10")
                val overrideIpHash = hasher.hash("ip:203.0.113.99")

                withAuditRequestContext(AuditRequestContext(ambientRequestId, ambientIpHash)) {
                    suspendTransaction(db = db) {
                        auditLog.appendInCurrentTransaction(
                            SecurityAuditEntry(
                                occurredAt = Instant.now(),
                                eventType = SecurityAuditEventType.PASSWORD_RESET_REQUESTED,
                                outcome = SecurityAuditOutcome.SUCCEEDED,
                                actorUserId = 1L,
                                targetType = "USER",
                                targetId = "1",
                            ),
                        )
                        auditLog.appendInCurrentTransaction(
                            SecurityAuditEntry(
                                occurredAt = Instant.now(),
                                eventType = SecurityAuditEventType.ADMIN_ACTION,
                                outcome = SecurityAuditOutcome.SUCCEEDED,
                                actorUserId = 1L,
                                requestId = overrideRequestId,
                                targetType = "COMPANY",
                                targetId = "9",
                                sourceIpHash = overrideIpHash,
                            ),
                        )
                    }
                }

                val ambientRow =
                    suspendTransaction(db = db) {
                        SecurityAuditLogTable
                            .selectAll()
                            .where { SecurityAuditLogTable.requestId eq ambientRequestId }
                            .single()
                    }
                assertEquals(ambientRequestId, ambientRow[SecurityAuditLogTable.requestId])
                assertEquals(ambientIpHash, ambientRow[SecurityAuditLogTable.sourceIpHash])

                val overrideRow =
                    suspendTransaction(db = db) {
                        SecurityAuditLogTable
                            .selectAll()
                            .where { SecurityAuditLogTable.requestId eq overrideRequestId }
                            .single()
                    }
                assertEquals(overrideRequestId, overrideRow[SecurityAuditLogTable.requestId])
                assertEquals(overrideIpHash, overrideRow[SecurityAuditLogTable.sourceIpHash])
            }
        }

    @Test
    fun `security_audit_log partitions monthly, rejects row mutations, and drops expired partitions past retention`() {
        skipIfNoDocker()

        withRealDatabaseDataSource { _, tx, dataSource ->
            val oldMonth = Instant.parse("2024-01-15T12:00:00Z")
            val currentMonth = Instant.now()
            val monthFormatter = DateTimeFormatter.ofPattern("yyyyMM").withZone(ZoneOffset.UTC)
            val expectedOldPartition = "security_audit_log_p_${monthFormatter.format(oldMonth)}"
            val expectedCurrentPartition = "security_audit_log_p_${monthFormatter.format(currentMonth)}"

            tx.transactional {
                TransactionManager.current().exec(
                    stmt = "SELECT ensure_security_audit_log_partition_for(?)",
                    args = listOf(InstantTimestamptzColumnType() to oldMonth),
                    explicitStatementType = StatementType.SELECT,
                ) { rs -> rs.next() }
                auditLog.appendInCurrentTransaction(
                    SecurityAuditEntry(
                        occurredAt = oldMonth,
                        eventType = SecurityAuditEventType.LOGIN_SUCCEEDED,
                        outcome = SecurityAuditOutcome.SUCCEEDED,
                        actorUserId = 1L,
                        requestId = "old-partition-req",
                    ),
                )
                auditLog.appendInCurrentTransaction(
                    SecurityAuditEntry(
                        occurredAt = currentMonth,
                        eventType = SecurityAuditEventType.LOGIN_SUCCEEDED,
                        outcome = SecurityAuditOutcome.SUCCEEDED,
                        actorUserId = 1L,
                        requestId = "current-partition-req",
                    ),
                )
            }

            val routing =
                tx.transactional {
                    TransactionManager.current().exec(
                        stmt =
                            """
                            SELECT request_id, tableoid::regclass::text
                            FROM security_audit_log
                            ORDER BY occurred_at ASC
                            """.trimIndent(),
                        explicitStatementType = StatementType.SELECT,
                    ) { rs ->
                        buildList {
                            while (rs.next()) add(rs.getString(1) to rs.getString(2))
                        }
                    }.orEmpty()
                }
            assertEquals(
                listOf(
                    "old-partition-req" to expectedOldPartition,
                    "current-partition-req" to expectedCurrentPartition,
                ),
                routing,
            )

            // Row-level DELETE on old partition row still fails with 42501.
            val deleteError =
                assertFailsWith<ExposedSQLException> {
                    tx.transactional {
                        SecurityAuditLogTable.deleteWhere { SecurityAuditLogTable.requestId eq "old-partition-req" }
                    }
                }
            assertEquals("42501", (deleteError.cause as? SQLException)?.sqlState)

            // Dropping expired monthly partition succeeds without triggering row-level 42501.
            val cutoff = currentMonth.minusSeconds(365L * 24 * 60 * 60)
            val dropped = SecurityAuditLogPartitionMaintenance.dropExpiredPartitions(dataSource, cutoff)
            assertTrue(expectedOldPartition in dropped)
            assertFalse(expectedCurrentPartition in dropped)

            val remainingOldRelCount =
                tx.transactional {
                    TransactionManager.current().exec(
                        stmt = "SELECT COUNT(*) FROM pg_class WHERE relname = ?",
                        args = listOf(VarCharColumnType() to expectedOldPartition),
                        explicitStatementType = StatementType.SELECT,
                    ) { rs -> if (rs.next()) rs.getLong(1) else -1L }
                }
            assertEquals(0L, remainingOldRelCount)
            assertEquals(1L, tx.transactional { SecurityAuditLogTable.selectAll().count() })
        }
    }
}
