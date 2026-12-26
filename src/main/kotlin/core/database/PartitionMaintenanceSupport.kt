/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import kotlinx.coroutines.delay
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds

private const val FIRST_PARAM_INDEX = 1
private const val SECOND_PARAM_INDEX = 2
private const val THIRD_PARAM_INDEX = 3
private const val SET_PARTITION_TIMEOUTS_SQL = "SET lock_timeout = '5s'; SET statement_timeout = '60s'"
private const val RESET_PARTITION_TIMEOUTS_SQL = "RESET lock_timeout; RESET statement_timeout"
private const val MAX_LOCK_RETRY_ATTEMPTS = 3
private const val SQL_STATE_LOCK_NOT_AVAILABLE = "55P03"
private val LOCK_RETRY_BACKOFF = 150.milliseconds

internal data class PartitionMaintenanceSpec(
    val parentTableName: String,
    val partitionNameRegex: Regex,
    val ensurePartitionsFunctionName: String,
    val listExpiredPartitionsSql: String,
)

internal data class ExpiredPartition(
    val name: String,
    val isDetachPending: Boolean,
)

internal object PartitionMaintenanceSupport {
    suspend fun ensurePartitions(
        dataSource: DataSource,
        spec: PartitionMaintenanceSpec,
        anchor: Instant?,
        unitsBack: Int,
        unitsAhead: Int,
    ): Int {
        require(unitsBack >= 0) { "unitsBack must be non-negative, was $unitsBack" }
        require(unitsAhead >= 0) { "unitsAhead must be non-negative, was $unitsAhead" }

        return withLockRetry {
            withAutoCommitConnection(dataSource) { connection ->
                executeEnsurePartitions(
                    connection = connection,
                    spec = spec,
                    anchor = anchor,
                    unitsBack = unitsBack,
                    unitsAhead = unitsAhead,
                )
            }
        }
    }

    suspend fun dropExpiredPartitions(
        dataSource: DataSource,
        spec: PartitionMaintenanceSpec,
        retentionCutoff: Instant,
        shouldDropPartition: (Connection, String) -> Boolean = { _, _ -> true },
    ): List<String> =
        withLockRetry {
            withAutoCommitConnection(dataSource) { connection ->
                listExpiredPartitions(connection, spec, retentionCutoff)
                    .mapNotNull { partition ->
                        dropPartitionIfAllowed(connection, spec, partition, shouldDropPartition)
                    }
            }
        }

    // ensurePartitionsFunctionName is a compile-time constant on our internal PartitionMaintenanceSpec.
    @Suppress("SqlInjection")
    private fun executeEnsurePartitions(
        connection: Connection,
        spec: PartitionMaintenanceSpec,
        anchor: Instant?,
        unitsBack: Int,
        unitsAhead: Int,
    ): Int {
        val sql =
            if (anchor == null) {
                "SELECT ${spec.ensurePartitionsFunctionName}(now(), ?, ?)"
            } else {
                "SELECT ${spec.ensurePartitionsFunctionName}(?, ?, ?)"
            }
        return connection.prepareStatement(sql).use { statement ->
            if (anchor == null) {
                statement.setInt(FIRST_PARAM_INDEX, unitsBack)
                statement.setInt(SECOND_PARAM_INDEX, unitsAhead)
            } else {
                statement.setObject(FIRST_PARAM_INDEX, OffsetDateTime.ofInstant(anchor, ZoneOffset.UTC))
                statement.setInt(SECOND_PARAM_INDEX, unitsBack)
                statement.setInt(THIRD_PARAM_INDEX, unitsAhead)
            }
            statement.executeQuery().use { resultSet ->
                check(resultSet.next()) { "${spec.ensurePartitionsFunctionName} returned no rows" }
                resultSet.getInt(FIRST_PARAM_INDEX)
            }
        }
    }

    private fun listExpiredPartitions(
        connection: Connection,
        spec: PartitionMaintenanceSpec,
        retentionCutoff: Instant,
    ): List<ExpiredPartition> =
        connection
            .prepareStatement(spec.listExpiredPartitionsSql)
            .use { statement ->
                statement.setObject(FIRST_PARAM_INDEX, OffsetDateTime.ofInstant(retentionCutoff, ZoneOffset.UTC))
                statement.executeQuery().use { resultSet ->
                    readValidatedExpiredPartitions(resultSet, spec)
                }
            }

    private fun readValidatedExpiredPartitions(
        resultSet: ResultSet,
        spec: PartitionMaintenanceSpec,
    ): List<ExpiredPartition> {
        val partitions = mutableListOf<ExpiredPartition>()
        while (resultSet.next()) {
            val partitionName = resultSet.getString(FIRST_PARAM_INDEX)
            require(spec.partitionNameRegex.matches(partitionName)) {
                "Unexpected ${spec.parentTableName} partition identifier: $partitionName"
            }
            val isDetachPending = resultSet.getBoolean(SECOND_PARAM_INDEX)
            partitions += ExpiredPartition(name = partitionName, isDetachPending = isDetachPending)
        }
        return partitions
    }

    @Suppress("SqlInjection")
    internal fun detachAndDropPartition(
        connection: Connection,
        spec: PartitionMaintenanceSpec,
        partition: ExpiredPartition,
    ) {
        require(spec.partitionNameRegex.matches(partition.name)) {
            "Unexpected ${spec.parentTableName} partition identifier: ${partition.name}"
        }
        val detachMode = if (partition.isDetachPending) "FINALIZE" else "CONCURRENTLY"
        // PostgreSQL DDL cannot parameterize table identifiers; partitionNameRegex strictly allowlists names.
        connection.createStatement().use { statement ->
            statement.execute(
                "ALTER TABLE ${spec.parentTableName} DETACH PARTITION ${partition.name} $detachMode",
            )
            statement.execute("DROP TABLE IF EXISTS ${partition.name}")
        }
    }

    internal fun <T> withAutoCommitConnection(
        dataSource: DataSource,
        block: (Connection) -> T,
    ): T =
        dataSource.connection.use { connection ->
            val previousAutoCommit = connection.autoCommit
            connection.autoCommit = true
            var primaryFailure: SQLException? = null
            try {
                executeStatement(connection, SET_PARTITION_TIMEOUTS_SQL)
                block(connection)
            } catch (failure: SQLException) {
                primaryFailure = failure
                throw failure
            } finally {
                restoreConnectionState(connection, previousAutoCommit, primaryFailure)
            }
        }
}

@Suppress("RedundantSuspendModifier") // Detekt K1 does not resolve Kotlin 2.x kotlinx.coroutines.delay().
private suspend fun <T> withLockRetry(operation: () -> T): T {
    var attempt = 1
    while (true) {
        val failure =
            try {
                return operation()
            } catch (sqlException: SQLException) {
                sqlException
            }
        if (attempt >= MAX_LOCK_RETRY_ATTEMPTS || !failure.isLockNotAvailable()) {
            throw failure
        }
        delay((LOCK_RETRY_BACKOFF * attempt).inWholeMilliseconds)
        attempt++
    }
}

private fun SQLException.isLockNotAvailable(): Boolean =
    generateSequence<Throwable>(this) { it.cause }
        .filterIsInstance<SQLException>()
        .any { it.sqlState == SQL_STATE_LOCK_NOT_AVAILABLE }

private fun restoreConnectionState(
    connection: Connection,
    previousAutoCommit: Boolean,
    primaryFailure: SQLException?,
) {
    if (connection.isClosed) return

    val resetFailure = runJdbcCleanup { executeStatement(connection, RESET_PARTITION_TIMEOUTS_SQL) }
    val autoCommitFailure =
        if (!previousAutoCommit) {
            runJdbcCleanup { connection.autoCommit = false }
        } else {
            null
        }
    val cleanupFailure = mergeFailures(resetFailure, autoCommitFailure) ?: return
    if (primaryFailure == null) {
        throw cleanupFailure
    }
    if (primaryFailure !== cleanupFailure) {
        primaryFailure.addSuppressed(cleanupFailure)
    }
}

private inline fun runJdbcCleanup(action: () -> Unit): SQLException? =
    try {
        action()
        null
    } catch (failure: SQLException) {
        failure
    }

private fun executeStatement(
    connection: Connection,
    sql: String,
) {
    connection.createStatement().use { statement ->
        statement.execute(sql)
    }
}

private fun mergeFailures(
    first: SQLException?,
    second: SQLException?,
): SQLException? =
    when {
        first == null -> second
        second == null || first === second -> first
        else -> first.apply { addSuppressed(second) }
    }
