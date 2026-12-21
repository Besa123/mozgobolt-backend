/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.audit

import com.mozgobolt.core.data.audit.database.SecurityAuditLogTable
import com.mozgobolt.core.domain.audit.SecurityAuditEntry
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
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
}
