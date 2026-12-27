/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import com.mozgobolt.core.utility.functions.runWithCleanup
import com.mozgobolt.core.utility.functions.runWithFailureCleanup
import java.sql.Connection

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
private fun <T> withSystemRlsReadTransaction(
    connection: Connection,
    block: (Connection) -> T,
): T {
    val wasAutoCommit = connection.autoCommit
    if (wasAutoCommit) {
        connection.autoCommit = false
    }
    var isCommitted = false
    return runWithCleanup(
        cleanup = { if (wasAutoCommit && !connection.isClosed) connection.autoCommit = true },
    ) {
        runWithFailureCleanup(
            onFailure = { if (wasAutoCommit && !isCommitted) connection.rollback() },
        ) {
            connection.createStatement().use { statement ->
                statement.execute(SET_SYSTEM_RLS_SCOPE_SQL)
            }
            val result = block(connection)
            if (wasAutoCommit) {
                connection.commit()
                isCommitted = true
            }
            result
        }
    }
}
