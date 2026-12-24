/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.repository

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

    private fun returningPreparedStatement(resultSet: ResultSet): PreparedStatement =
        proxy { methodName, _ ->
            when (methodName) {
                "setObject", "close" -> Unit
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
