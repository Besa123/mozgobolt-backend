/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core

import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.domain.model.UserRole
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RealDatabaseTestSupportRealDatabaseTest {
    @Test
    fun `withRealDatabase seeds users 1 and 2 via DSL`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val seededUsers =
                tx.transactional {
                    UsersTable
                        .select(UsersTable.id, UsersTable.email, UsersTable.role)
                        .where { UsersTable.id inList listOf(1L, 2L) }
                        .orderBy(UsersTable.id to SortOrder.ASC)
                        .map { row ->
                            Triple(
                                row[UsersTable.id].value,
                                row[UsersTable.email],
                                row[UsersTable.role],
                            )
                        }
                }

            assertEquals(
                listOf(
                    Triple(1L, "test-user-1@example.com", UserRole.BUYER),
                    Triple(2L, "test-user-2@example.com", UserRole.BUYER),
                ),
                seededUsers,
            )
        }
    }

    @Test
    fun `captureExecutedSql counts statements and unregisters interceptor afterward`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            tx.transactional {
                val (selectedIds, capturedSql) =
                    captureExecutedSql {
                        val firstId = selectUserId(1L)
                        val secondId = selectUserId(2L)
                        firstId to secondId
                    }

                assertEquals(1L to 2L, selectedIds)
                assertEquals(2, capturedSql.size)
                assertTrue(capturedSql.all { sql -> sql.contains("SELECT", ignoreCase = true) })

                // Subsequent statements outside the capture block must not leak into the returned list.
                assertEquals(1L, selectUserId(1L))
                assertEquals(2, capturedSql.size)

                assertFailsWith<IllegalStateException> {
                    captureExecutedSql {
                        selectUserId(1L)
                        error("simulated failure inside capture block")
                    }
                }

                // After a failed capture block, no stale interceptor remains registered.
                val (_, afterFailureSql) = captureExecutedSql { selectUserId(2L) }
                assertEquals(1, afterFailureSql.size)
            }
        }
    }

    @Test
    fun `assertQueryCount and assertMaxQueryCount enforce bounds and clean up interceptors`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            tx.transactional {
                val firstId =
                    assertQueryCount(expected = 1, message = "single user lookup") {
                        selectUserId(1L)
                    }
                assertEquals(1L, firstId)

                val secondId =
                    assertMaxQueryCount(max = 2, message = "two user lookups") {
                        selectUserId(1L)
                        selectUserId(2L)
                    }
                assertEquals(2L, secondId)

                assertFailsWith<AssertionError> {
                    assertQueryCount(expected = 1) {
                        selectUserId(1L)
                        selectUserId(2L)
                    }
                }

                assertFailsWith<AssertionError> {
                    assertMaxQueryCount(max = 1) {
                        selectUserId(1L)
                        selectUserId(2L)
                    }
                }

                // Verify interceptors were unregistered even when assertions failed.
                assertEquals(1L, assertQueryCount(expected = 1) { selectUserId(1L) })
            }
        }
    }

    @Test
    fun `explainAnalyzeBuffers returns PostgreSQL 18 execution plan with Execution Time and Buffers`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val planLines =
                tx.transactional {
                    explainAnalyzeBuffers(
                        sql = "SELECT id FROM users WHERE id = ?",
                        args = listOf(LongColumnType() to 1L),
                    )
                }
            val planText = planLines.joinToString(separator = "\n")

            assertTrue(planLines.isNotEmpty(), "Expected EXPLAIN (ANALYZE, BUFFERS) to return plan lines")
            assertTrue("Execution Time:" in planText, "Expected Execution Time in plan:\n$planText")
            assertTrue("Buffers:" in planText, "Expected Buffers in plan:\n$planText")
        }
    }

    private fun selectUserId(userId: Long): Long =
        UsersTable
            .select(UsersTable.id)
            .where { UsersTable.id eq userId }
            .single()[UsersTable.id]
            .value
}
