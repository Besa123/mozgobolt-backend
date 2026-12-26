/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.repository

import com.mozgobolt.feature.compliance.domain.ScopedLegalHolds
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.time.Instant
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import java.sql.Array as SqlArray

class VehicleLocationPartitionMaintenanceTest {
    @Test
    fun `dropExpiredPartitions preserves primary failure when restoreAutoCommit also fails`() =
        runBlocking {
            val primaryFailure = SQLException("partition query failed")
            val restoreFailure = SQLException("connection is dead")
            val dataSource =
                failingRestoreDataSource(
                    primaryFailure = primaryFailure,
                    restoreFailure = restoreFailure,
                )

            val actual =
                assertFailsWith<SQLException> {
                    VehicleLocationPartitionMaintenance.dropExpiredPartitions(
                        dataSource = dataSource,
                        retentionCutoff = Instant.parse("2026-01-01T00:00:00Z"),
                    )
                }

            assertSame(primaryFailure, actual)
            assertEquals(listOf(restoreFailure), actual.suppressed.toList())
        }

    @Test
    fun `dropExpiredPartitions issues FINALIZE for detach_pending partitions and CONCURRENTLY otherwise`() =
        runBlocking {
            val executedDdl = mutableListOf<String>()
            val dataSource =
                recordingDataSource(
                    rows =
                        listOf(
                            "vehicle_locations_p_20250106" to true,
                            "vehicle_locations_p_20250113" to false,
                        ),
                    executedDdl = executedDdl,
                )

            val dropped =
                VehicleLocationPartitionMaintenance.dropExpiredPartitions(
                    dataSource = dataSource,
                    retentionCutoff = Instant.parse("2026-02-01T00:00:00Z"),
                )

            assertEquals(
                listOf("vehicle_locations_p_20250106", "vehicle_locations_p_20250113"),
                dropped,
            )
            assertEquals(
                listOf(
                    "SET lock_timeout = '5s'; SET statement_timeout = '60s'",
                    "ALTER TABLE vehicle_locations DETACH PARTITION vehicle_locations_p_20250106 FINALIZE",
                    "DROP TABLE IF EXISTS vehicle_locations_p_20250106",
                    "ALTER TABLE vehicle_locations DETACH PARTITION vehicle_locations_p_20250113 CONCURRENTLY",
                    "DROP TABLE IF EXISTS vehicle_locations_p_20250113",
                    "RESET lock_timeout; RESET statement_timeout",
                ),
                executedDdl,
            )
        }

    @Test
    fun `dropExpiredPartitions skips only partitions containing held rows and enables system RLS scope`() =
        runBlocking {
            val executedStatements = mutableListOf<String>()
            val holdQueries = mutableListOf<String>()
            val boundArrays = mutableListOf<Pair<String, List<Any?>>>()
            val txEvents = mutableListOf<String>()
            val expiredRows =
                listOf(
                    "vehicle_locations_p_20250106" to false,
                    "vehicle_locations_p_20250113" to false,
                )
            val dataSource =
                holdCheckDataSource(
                    expiredRows = expiredRows,
                    heldPartitionNames = setOf("vehicle_locations_p_20250106"),
                    executedStatements = executedStatements,
                    holdQueries = holdQueries,
                    boundArrays = boundArrays,
                    txEvents = txEvents,
                )

            val dropped =
                VehicleLocationPartitionMaintenance.dropExpiredPartitions(
                    dataSource = dataSource,
                    retentionCutoff = Instant.parse("2026-02-01T00:00:00Z"),
                    holdScope =
                        ScopedLegalHolds(
                            userIds = setOf(42L),
                            companyIds = setOf(7L),
                            vehicleIds = setOf(99L),
                        ),
                )

            assertEquals(listOf("vehicle_locations_p_20250113"), dropped)
            assertEquals(2, holdQueries.size)
            assertEquals(
                listOf(
                    "SELECT set_config('app.rls_scope', 'system', true)",
                    "SELECT set_config('app.rls_scope', 'system', true)",
                ),
                executedStatements.filter { sql -> "set_config" in sql },
            )
            assertEquals(
                listOf(
                    "SET lock_timeout = '5s'; SET statement_timeout = '60s'",
                    "SELECT set_config('app.rls_scope', 'system', true)",
                    "SELECT set_config('app.rls_scope', 'system', true)",
                    "ALTER TABLE vehicle_locations DETACH PARTITION vehicle_locations_p_20250113 CONCURRENTLY",
                    "DROP TABLE IF EXISTS vehicle_locations_p_20250113",
                    "RESET lock_timeout; RESET statement_timeout",
                ),
                executedStatements,
            )
            assertEquals(
                listOf(
                    "setAutoCommit(false)",
                    "commit",
                    "setAutoCommit(true)",
                    "setAutoCommit(false)",
                    "commit",
                    "setAutoCommit(true)",
                    "setAutoCommit(false)",
                ),
                txEvents,
            )
            assertEquals(6, boundArrays.size)
        }

    private fun failingRestoreDataSource(
        primaryFailure: SQLException,
        restoreFailure: SQLException,
    ): DataSource =
        singleConnectionDataSource(
            failingRestoreConnection(
                preparedStatement = failingPreparedStatement(primaryFailure),
                restoreFailure = restoreFailure,
            ),
        )

    private fun recordingDataSource(
        rows: List<Pair<String, Boolean>>,
        executedDdl: MutableList<String>,
    ): DataSource =
        singleConnectionDataSource(
            recordingConnection(
                preparedStatement = returningPreparedStatement(listResultSet(rows)),
                statement = recordingStatement(executedDdl),
            ),
        )

    private fun singleConnectionDataSource(connection: Connection): DataSource =
        proxy { methodName, _ ->
            if (methodName == "getConnection") {
                connection
            } else {
                error("Unexpected DataSource call: $methodName")
            }
        }

    private fun failingPreparedStatement(primaryFailure: SQLException): PreparedStatement =
        proxy { methodName, _ ->
            when (methodName) {
                "setObject", "close" -> Unit
                "executeQuery" -> throw primaryFailure
                else -> error("Unexpected PreparedStatement call: $methodName")
            }
        }

    private fun failingRestoreConnection(
        preparedStatement: PreparedStatement,
        restoreFailure: SQLException,
    ): Connection =
        proxy { methodName, args ->
            when (methodName) {
                "getAutoCommit", "isClosed" -> false
                "setAutoCommit" -> if (args?.firstOrNull() == false) throw restoreFailure else Unit
                "createStatement" -> recordingStatement(mutableListOf())
                "prepareStatement" -> preparedStatement
                "close" -> Unit
                else -> error("Unexpected Connection call: $methodName")
            }
        }

    private fun listResultSet(rows: List<Pair<String, Boolean>>): ResultSet {
        var rowIndex = -1
        return proxy { methodName, _ ->
            when (methodName) {
                "next" -> ++rowIndex < rows.size
                "getString" -> rows[rowIndex].first
                "getBoolean" -> rows[rowIndex].second
                "close" -> Unit
                else -> error("Unexpected ResultSet call: $methodName")
            }
        }
    }

    private fun holdCheckDataSource(
        expiredRows: List<Pair<String, Boolean>>,
        heldPartitionNames: Set<String>,
        executedStatements: MutableList<String>,
        holdQueries: MutableList<String>,
        boundArrays: MutableList<Pair<String, List<Any?>>>,
        txEvents: MutableList<String>,
    ): DataSource {
        var autoCommitState = false
        var initializedAutoCommit = false
        val connection =
            proxy<Connection> { methodName, args ->
                when (methodName) {
                    "getAutoCommit" -> {
                        autoCommitState
                    }

                    "setAutoCommit" -> {
                        val next = (args?.firstOrNull() ?: error("missing autoCommit arg")) as Boolean
                        autoCommitState = next
                        if (initializedAutoCommit) txEvents += "setAutoCommit($next)" else initializedAutoCommit = true
                    }

                    "commit", "rollback" -> {
                        txEvents += methodName
                    }

                    "isClosed" -> {
                        false
                    }

                    "close" -> {
                        // no-op
                    }

                    "createStatement", "createArrayOf", "prepareStatement" -> {
                        handleHoldCheckStatementCall(
                            methodName = methodName,
                            args = args,
                            expiredRows = expiredRows,
                            heldPartitionNames = heldPartitionNames,
                            executedStatements = executedStatements,
                            holdQueries = holdQueries,
                            boundArrays = boundArrays,
                        )
                    }

                    else -> {
                        error("Unexpected Connection call: $methodName")
                    }
                }
            }
        return singleConnectionDataSource(connection)
    }

    private fun handleHoldCheckStatementCall(
        methodName: String,
        args: Array<out Any?>?,
        expiredRows: List<Pair<String, Boolean>>,
        heldPartitionNames: Set<String>,
        executedStatements: MutableList<String>,
        holdQueries: MutableList<String>,
        boundArrays: MutableList<Pair<String, List<Any?>>>,
    ): Any =
        when (methodName) {
            "createStatement" -> recordingStatement(executedStatements)
            "createArrayOf" -> recordSqlArray(args, boundArrays)
            else -> prepareHoldOrExpiredStatement(args, expiredRows, heldPartitionNames, holdQueries)
        }

    private fun recordSqlArray(
        args: Array<out Any?>?,
        boundArrays: MutableList<Pair<String, List<Any?>>>,
    ): SqlArray {
        val typeName = (args?.get(0) ?: error("missing typeName")) as String
        val rawElements = (args[1] ?: error("missing array elements")) as Array<*>
        boundArrays += typeName to rawElements.toList()
        return proxy { arrayMethod, _ -> error("Unexpected SqlArray call: $arrayMethod") }
    }

    private fun prepareHoldOrExpiredStatement(
        args: Array<out Any?>?,
        expiredRows: List<Pair<String, Boolean>>,
        heldPartitionNames: Set<String>,
        holdQueries: MutableList<String>,
    ): PreparedStatement {
        val sql = (args?.firstOrNull() ?: error("missing sql")) as String
        return if ("EXISTS" in sql) {
            holdQueries += sql
            val hasHeld = heldPartitionNames.any { name -> name in sql }
            returningPreparedStatement(booleanResultSet(hasHeld))
        } else {
            returningPreparedStatement(listResultSet(expiredRows))
        }
    }

    private fun booleanResultSet(value: Boolean): ResultSet {
        var read = false
        return proxy { methodName, _ ->
            when (methodName) {
                "next" -> {
                    val hasNext = !read
                    read = true
                    hasNext
                }

                "getBoolean" -> {
                    value
                }

                "close" -> {
                    // no-op
                }

                else -> {
                    error("Unexpected ResultSet call: $methodName")
                }
            }
        }
    }

    private fun returningPreparedStatement(resultSet: ResultSet): PreparedStatement =
        proxy { methodName, _ ->
            when (methodName) {
                "setObject", "setArray", "close" -> Unit
                "executeQuery" -> resultSet
                else -> error("Unexpected PreparedStatement call: $methodName")
            }
        }

    private fun recordingStatement(executedDdl: MutableList<String>): Statement =
        proxy { methodName, args ->
            when (methodName) {
                "execute" -> executedDdl.add(requireNotNull(args?.firstOrNull()).toString())
                "close" -> Unit
                else -> error("Unexpected Statement call: $methodName")
            }
        }

    private fun recordingConnection(
        preparedStatement: PreparedStatement,
        statement: Statement,
    ): Connection =
        proxy { methodName, _ ->
            when (methodName) {
                "getAutoCommit", "isClosed" -> false
                "setAutoCommit", "close" -> Unit
                "prepareStatement" -> preparedStatement
                "createStatement" -> statement
                else -> error("Unexpected Connection call: $methodName")
            }
        }

    private inline fun <reified T : Any> proxy(
        crossinline handler: (methodName: String, args: Array<out Any?>?) -> Any?,
    ): T =
        requireNotNull(
            T::class.java.cast(
                Proxy.newProxyInstance(
                    T::class.java.classLoader,
                    arrayOf(T::class.java),
                ) { _, method, args ->
                    handler(method.name, args)
                },
            ),
        )
}
