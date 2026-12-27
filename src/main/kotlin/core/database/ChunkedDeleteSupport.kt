/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager

internal const val DEFAULT_PURGE_BATCH_SIZE = 1_000
internal const val DEFAULT_MAX_PURGE_BATCHES_PER_TICK = 100

internal enum class ChunkedCtidPurgeTable(
    val tableName: String,
) {
    IDEMPOTENCY_KEYS("idempotency_keys"),
    VEHICLE_PINGS("vehicle_pings"),
}

internal fun deleteChunkedBatchByLongId(
    table: LongIdTable,
    batchLimit: Int = DEFAULT_PURGE_BATCH_SIZE,
    condition: () -> Op<Boolean>,
): Int {
    requirePositiveBatchLimit(batchLimit)
    val batchIds =
        table
            .select(table.id)
            .where { condition() }
            .orderBy(table.id to SortOrder.ASC)
            .limit(batchLimit)
            .forUpdate(ForUpdateOption.PostgreSQL.ForUpdate(mode = ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED))
    // Repeat condition() on outer DELETE so concurrent MVCC EvalPlanQual rechecks cannot delete updated rows.
    return table.deleteWhere { (table.id inSubQuery batchIds) and condition() }
}

internal fun deleteAllChunkedByLongId(
    table: LongIdTable,
    batchLimit: Int = DEFAULT_PURGE_BATCH_SIZE,
    condition: () -> Op<Boolean>,
): Int =
    drainChunkedDeletes(batchLimit) {
        deleteChunkedBatchByLongId(table = table, batchLimit = batchLimit, condition = condition)
    }

@Suppress("SqlInjection", "CommandInjection")
internal fun deleteChunkedBatchByCtid(
    table: ChunkedCtidPurgeTable,
    wherePredicateSql: String,
    args: List<Pair<IColumnType<*>, Any?>>,
    batchLimit: Int = DEFAULT_PURGE_BATCH_SIZE,
): Int {
    requirePositiveBatchLimit(batchLimit)
    val sql =
        """
        WITH target AS (
            SELECT ctid
            FROM ${table.tableName}
            WHERE $wherePredicateSql
            LIMIT ?
            FOR UPDATE SKIP LOCKED
        ),
        deleted AS (
            DELETE FROM ${table.tableName}
            WHERE ctid IN (SELECT ctid FROM target)
              AND $wherePredicateSql
            RETURNING 1
        )
        SELECT count(*) FROM deleted
        """.trimIndent()
    return checkNotNull(
        TransactionManager.current().exec(
            stmt = sql,
            args = args + (IntegerColumnType() to batchLimit) + args,
            explicitStatementType = StatementType.SELECT,
        ) { rs ->
            if (rs.next()) rs.getInt(1) else 0
        },
    )
}

internal inline fun drainChunkedDeletes(
    batchLimit: Int = DEFAULT_PURGE_BATCH_SIZE,
    deleteBatch: () -> Int,
): Int {
    requirePositiveBatchLimit(batchLimit)
    var totalDeleted = 0
    while (true) {
        val deleted = deleteBatch()
        totalDeleted += deleted
        if (deleted < batchLimit) return totalDeleted
    }
}

internal suspend inline fun drainChunkedBatchesAcrossTransactions(
    batchLimit: Int = DEFAULT_PURGE_BATCH_SIZE,
    maxBatches: Int = DEFAULT_MAX_PURGE_BATCHES_PER_TICK,
    firstBatchCount: Int? = null,
    crossinline runBatch: suspend () -> Int,
): Int {
    requirePositiveBatchLimit(batchLimit)
    require(maxBatches > 0) { "maxBatches must be positive, got $maxBatches" }
    var totalDeleted = firstBatchCount ?: runBatch()
    var lastBatchCount = totalDeleted
    var batchNumber = 1
    while (lastBatchCount == batchLimit && batchNumber < maxBatches) {
        lastBatchCount = runBatch()
        totalDeleted += lastBatchCount
        batchNumber++
    }
    return totalDeleted
}

@PublishedApi
internal fun requirePositiveBatchLimit(batchLimit: Int) {
    require(batchLimit > 0) { "batchLimit must be positive, got $batchLimit" }
}
