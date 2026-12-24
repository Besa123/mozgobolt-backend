/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.audit

import com.mozgobolt.core.data.audit.database.SecurityAuditLogTable
import com.mozgobolt.core.domain.audit.SecurityAuditEntry
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.core.observability.AuditRequestContext
import com.mozgobolt.core.observability.AuditSourceIpHasher
import com.mozgobolt.core.observability.withAuditRequestContext
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import kotlinx.coroutines.runBlocking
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
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
}
