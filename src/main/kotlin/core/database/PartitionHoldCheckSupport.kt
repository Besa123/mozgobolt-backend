/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import java.sql.Connection
import java.sql.SQLException

private const val SET_SYSTEM_RLS_SCOPE_SQL = "SELECT set_config('app.rls_scope', 'system', true)"

internal sealed interface SqlArrayParam {
    val sqlTypeName: String
    val elements: Array<*>

    class BigInt(
        values: Collection<Long>,
    ) : SqlArrayParam {
        override val sqlTypeName: String = "bigint"
        override val elements: Array<*> = values.toTypedArray()
    }

    class Text(
        values: Collection<String>,
    ) : SqlArrayParam {
        override val sqlTypeName: String = "text"
        override val elements: Array<*> = values.toTypedArray()
    }
}

internal data class PartitionHoldPredicate(
    val whereSql: String,
    val params: List<SqlArrayParam>,
)

internal fun dropPartitionIfAllowed(
    connection: Connection,
    spec: PartitionMaintenanceSpec,
    partition: ExpiredPartition,
    shouldDropPartition: (Connection, String) -> Boolean,
): String? {
    if (!shouldDropPartition(connection, partition.name)) return null
    PartitionMaintenanceSupport.detachAndDropPartition(connection, spec, partition)
    return partition.name
}

@Suppress("SqlInjection")
internal fun partitionContainsHeldRows(
    connection: Connection,
    spec: PartitionMaintenanceSpec,
    partitionName: String,
    predicate: PartitionHoldPredicate,
): Boolean {
    require(spec.partitionNameRegex.matches(partitionName)) {
        "Unexpected ${spec.parentTableName} partition identifier: $partitionName"
    }
    require(predicate.whereSql.isNotBlank() && predicate.params.isNotEmpty()) {
        "Partition hold predicate must contain at least one condition and parameter"
    }
    // PostgreSQL cannot parameterize partition table identifiers; partitionNameRegex strictly allowlists names.
    val sql = "SELECT EXISTS (SELECT 1 FROM $partitionName WHERE ${predicate.whereSql})"
    return withSystemRlsReadTransaction(connection) { txConnection ->
        txConnection.prepareStatement(sql).use { statement ->
            predicate.params.forEachIndexed { index, param ->
                statement.setArray(index + 1, txConnection.createArrayOf(param.sqlTypeName, param.elements))
            }
            statement.executeQuery().use { resultSet ->
                resultSet.next() && resultSet.getBoolean(1)
            }
        }
    }
}

// JDBC transaction boundary: roll back any non-SQL failure before restoring autoCommit, then rethrow.
@Suppress("TooGenericExceptionCaught")
private fun <T> withSystemRlsReadTransaction(
    connection: Connection,
    block: (Connection) -> T,
): T {
    val wasAutoCommit = connection.autoCommit
    if (wasAutoCommit) {
        connection.autoCommit = false
    }
    var isCommitted = false
    var primaryFailure: Throwable? = null
    try {
        connection.createStatement().use { statement ->
            statement.execute(SET_SYSTEM_RLS_SCOPE_SQL)
        }
        val result = block(connection)
        if (wasAutoCommit) {
            connection.commit()
            isCommitted = true
        }
        return result
    } catch (failure: Throwable) {
        primaryFailure = failure
        if (wasAutoCommit && !isCommitted) {
            rollbackQuietly(connection, failure)
        }
        throw failure
    } finally {
        restoreAutoCommitIfChanged(connection, wasAutoCommit, primaryFailure)
    }
}

private fun rollbackQuietly(
    connection: Connection,
    primaryFailure: Throwable,
) {
    try {
        connection.rollback()
    } catch (rollbackFailure: SQLException) {
        if (primaryFailure !== rollbackFailure) {
            primaryFailure.addSuppressed(rollbackFailure)
        }
    }
}

private fun restoreAutoCommitIfChanged(
    connection: Connection,
    previousAutoCommit: Boolean,
    primaryFailure: Throwable?,
) {
    if (!previousAutoCommit || connection.isClosed) return
    try {
        connection.autoCommit = true
    } catch (restoreFailure: SQLException) {
        if (primaryFailure == null) {
            throw restoreFailure
        }
        if (primaryFailure !== restoreFailure) {
            primaryFailure.addSuppressed(restoreFailure)
        }
    }
}
