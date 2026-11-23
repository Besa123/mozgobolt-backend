/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.repository

import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import javax.sql.DataSource

/**
 * Manages weekly `vehicle_locations` RANGE partitions outside Exposed transaction blocks.
 *
 * `ALTER TABLE ... DETACH PARTITION ... CONCURRENTLY` cannot execute inside a transaction block,
 * so both helpers borrow a JDBC connection and run with `autoCommit = true`.
 */
object VehicleLocationPartitionMaintenance {
    const val DEFAULT_WEEKS_BACK = 10
    const val DEFAULT_WEEKS_AHEAD = 4

    private const val FIRST_PARAM_INDEX = 1
    private const val SECOND_PARAM_INDEX = 2
    private const val THIRD_PARAM_INDEX = 3
    private const val LIST_EXPIRED_PARTITIONS_SQL =
        "SELECT partition_name, detach_pending FROM list_expired_vehicle_locations_partitions(?)"
    private val PARTITION_NAME_REGEX = Regex("^vehicle_locations_p_\\d{8}$")

    fun ensurePartitions(
        dataSource: DataSource,
        anchor: Instant? = null,
        weeksBack: Int = DEFAULT_WEEKS_BACK,
        weeksAhead: Int = DEFAULT_WEEKS_AHEAD,
    ): Int {
        require(weeksBack >= 0) { "weeksBack must be non-negative, was $weeksBack" }
        require(weeksAhead >= 0) { "weeksAhead must be non-negative, was $weeksAhead" }

        return withAutoCommitConnection(dataSource) { connection ->
            executeEnsurePartitions(
                connection = connection,
                anchor = anchor,
                weeksBack = weeksBack,
                weeksAhead = weeksAhead,
            )
        }
    }

    fun dropExpiredPartitions(
        dataSource: DataSource,
        retentionCutoff: Instant,
    ): List<String> =
        withAutoCommitConnection(dataSource) { connection ->
            val expiredPartitions = listExpiredPartitions(connection, retentionCutoff)
            expiredPartitions.forEach { partition ->
                detachAndDropPartition(connection, partition)
            }
            expiredPartitions.map(ExpiredPartition::name)
        }

    private fun executeEnsurePartitions(
        connection: Connection,
        anchor: Instant?,
        weeksBack: Int,
        weeksAhead: Int,
    ): Int {
        val sql =
            if (anchor == null) {
                "SELECT ensure_vehicle_locations_partitions(now(), ?, ?)"
            } else {
                "SELECT ensure_vehicle_locations_partitions(?, ?, ?)"
            }
        return connection.prepareStatement(sql).use { statement ->
            if (anchor == null) {
                statement.setInt(FIRST_PARAM_INDEX, weeksBack)
                statement.setInt(SECOND_PARAM_INDEX, weeksAhead)
            } else {
                statement.setObject(FIRST_PARAM_INDEX, OffsetDateTime.ofInstant(anchor, ZoneOffset.UTC))
                statement.setInt(SECOND_PARAM_INDEX, weeksBack)
                statement.setInt(THIRD_PARAM_INDEX, weeksAhead)
            }
            statement.executeQuery().use { resultSet ->
                check(resultSet.next()) { "ensure_vehicle_locations_partitions returned no rows" }
                resultSet.getInt(FIRST_PARAM_INDEX)
            }
        }
    }

    private fun listExpiredPartitions(
        connection: Connection,
        retentionCutoff: Instant,
    ): List<ExpiredPartition> =
        connection
            .prepareStatement(LIST_EXPIRED_PARTITIONS_SQL)
            .use { statement ->
                statement.setObject(FIRST_PARAM_INDEX, OffsetDateTime.ofInstant(retentionCutoff, ZoneOffset.UTC))
                statement.executeQuery().use(::readValidatedExpiredPartitions)
            }

    private fun readValidatedExpiredPartitions(resultSet: ResultSet): List<ExpiredPartition> {
        val partitions = mutableListOf<ExpiredPartition>()
        while (resultSet.next()) {
            val partitionName = resultSet.getString(FIRST_PARAM_INDEX)
            require(PARTITION_NAME_REGEX.matches(partitionName)) {
                "Unexpected vehicle_locations partition identifier: $partitionName"
            }
            val isDetachPending = resultSet.getBoolean(SECOND_PARAM_INDEX)
            partitions += ExpiredPartition(name = partitionName, isDetachPending = isDetachPending)
        }
        return partitions
    }

    @Suppress("SqlInjection")
    private fun detachAndDropPartition(
        connection: Connection,
        partition: ExpiredPartition,
    ) {
        require(PARTITION_NAME_REGEX.matches(partition.name)) {
            "Unexpected vehicle_locations partition identifier: ${partition.name}"
        }
        val detachMode = if (partition.isDetachPending) "FINALIZE" else "CONCURRENTLY"
        // PostgreSQL DDL cannot parameterize table identifiers; PARTITION_NAME_REGEX strictly allowlists names.
        connection.createStatement().use { statement ->
            statement.execute("ALTER TABLE vehicle_locations DETACH PARTITION ${partition.name} $detachMode")
            statement.execute("DROP TABLE IF EXISTS ${partition.name}")
        }
    }

    private fun <T> withAutoCommitConnection(
        dataSource: DataSource,
        block: (Connection) -> T,
    ): T =
        dataSource.connection.use { connection ->
            val previousAutoCommit = connection.autoCommit
            connection.autoCommit = true
            var primaryFailure: SQLException? = null
            try {
                block(connection)
            } catch (failure: SQLException) {
                primaryFailure = failure
                throw failure
            } finally {
                restoreAutoCommit(connection, previousAutoCommit, primaryFailure)
            }
        }

    private data class ExpiredPartition(
        val name: String,
        val isDetachPending: Boolean,
    )
}

private fun restoreAutoCommit(
    connection: Connection,
    previousAutoCommit: Boolean,
    primaryFailure: SQLException?,
) {
    if (previousAutoCommit) return
    try {
        if (!connection.isClosed) {
            connection.autoCommit = false
        }
    } catch (restoreFailure: SQLException) {
        if (primaryFailure == null) {
            throw restoreFailure
        }
        if (primaryFailure !== restoreFailure) {
            primaryFailure.addSuppressed(restoreFailure)
        }
    }
}
