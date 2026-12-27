/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.data.repository

import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.feature.sync.data.database.SyncEventsTable
import com.mozgobolt.feature.sync.data.mapper.toSyncEvent
import com.mozgobolt.feature.sync.domain.SyncRepository
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncEvent
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.sync.domain.model.SyncPage
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.time.Instant

const val SYNC_NOTIFY_CHANNEL = "sync_events"
internal const val SYNC_USER_LOCK_NAMESPACE = 0x4D5A4254L

class SyncRepositoryI : SyncRepository {
    override suspend fun currentDatabaseTime(): Instant = PostgresDatabaseClock.now()

    @Suppress("CommandInjection", "SqlInjection")
    override suspend fun record(
        userId: Long,
        entityType: SyncEntityType,
        entityId: Long,
        operation: SyncOperation,
        originDeviceId: String?,
    ): SyncEvent {
        lockUserSyncEvents(userId)
        val occurredAt = PostgresDatabaseClock.now()

        val insertedId =
            SyncEventsTable
                .insert {
                    it[SyncEventsTable.userId] = userId
                    it[SyncEventsTable.entityType] = entityType.name
                    it[SyncEventsTable.entityId] = entityId
                    it[SyncEventsTable.operation] = operation.name
                    it[SyncEventsTable.occurredAt] = occurredAt
                }[SyncEventsTable.id]

        TransactionManager.current().exec(
            stmt = "SELECT pg_notify(?, ?)",
            args =
                listOf(
                    VarCharColumnType() to SYNC_NOTIFY_CHANNEL,
                    VarCharColumnType() to "$userId:$insertedId:${originDeviceId.orEmpty()}",
                ),
        )

        return SyncEvent(
            id = insertedId,
            userId = userId,
            entityType = entityType,
            entityId = entityId,
            operation = operation,
            occurredAt = occurredAt,
        )
    }

    @Suppress("CommandInjection", "SqlInjection")
    override suspend fun recordAll(changes: List<SyncChange>): List<SyncEvent> {
        if (changes.isEmpty()) return emptyList()
        if (changes.size == 1) {
            val single = changes.single()
            return listOf(
                record(
                    userId = single.userId,
                    entityType = single.entityType,
                    entityId = single.entityId,
                    operation = single.operation,
                    originDeviceId = single.originDeviceId,
                ),
            )
        }

        val sorted = changes.sortedBy(SyncChange::userId)
        val distinctUserIds = sorted.map(SyncChange::userId).distinct()
        lockUsersSyncEvents(distinctUserIds)
        val occurredAt = PostgresDatabaseClock.now()

        val events =
            buildList(sorted.size) {
                sorted.chunked(BATCH_INSERT_CHUNK_SIZE).forEach { chunk ->
                    val insertedRows =
                        SyncEventsTable.batchInsert(
                            data = chunk,
                            shouldReturnGeneratedValues = true,
                            useMultiRowValues = true,
                        ) { change ->
                            this[SyncEventsTable.userId] = change.userId
                            this[SyncEventsTable.entityType] = change.entityType.name
                            this[SyncEventsTable.entityId] = change.entityId
                            this[SyncEventsTable.operation] = change.operation.name
                            this[SyncEventsTable.occurredAt] = occurredAt
                        }
                    chunk.zip(insertedRows).forEach { (change, row) ->
                        add(
                            SyncEvent(
                                id = row[SyncEventsTable.id],
                                userId = change.userId,
                                entityType = change.entityType,
                                entityId = change.entityId,
                                operation = change.operation,
                                occurredAt = occurredAt,
                            ),
                        )
                    }
                }
            }

        val payloads =
            sorted
                .zip(events)
                .map { (change, event) -> "${event.userId}:${event.id}:${change.originDeviceId.orEmpty()}" }
        notifyBatch(payloads)
        return events
    }

    @Suppress("CommandInjection")
    private fun lockUsersSyncEvents(sortedDistinctUserIds: List<Long>) {
        TransactionManager.current().exec(
            stmt =
                "SELECT pg_advisory_xact_lock(hashtextextended('sync_events:' || u::text, ?)) " +
                    "FROM unnest(?::bigint[]) AS u ORDER BY u",
            args =
                listOf(
                    LongColumnType() to SYNC_USER_LOCK_NAMESPACE,
                    ArrayColumnType<Long, List<Long>>(LongColumnType()) to sortedDistinctUserIds,
                ),
            explicitStatementType = StatementType.SELECT,
        ) { resultSet ->
            while (resultSet.next()) {
                // Drain every lock row so PostgreSQL acquires all advisory locks in sorted order.
            }
        }
    }

    @Suppress("CommandInjection")
    private fun notifyBatch(payloads: List<String>) {
        if (payloads.isEmpty()) return
        TransactionManager.current().exec(
            stmt = "SELECT pg_notify(?, payload) FROM unnest(?::text[]) AS payload",
            args =
                listOf(
                    VarCharColumnType() to SYNC_NOTIFY_CHANNEL,
                    ArrayColumnType<String, List<String>>(TextColumnType()) to payloads,
                ),
            explicitStatementType = StatementType.SELECT,
        ) { resultSet ->
            while (resultSet.next()) {
                // Drain every notification row.
            }
        }
    }

    // The transaction-level lock is held through commit, keeping each user's sequence IDs commit-ordered.
    @Suppress("CommandInjection")
    private fun lockUserSyncEvents(userId: Long) {
        TransactionManager.current().exec(
            stmt = "SELECT pg_advisory_xact_lock(hashtextextended(?, ?))",
            args =
                listOf(
                    VarCharColumnType() to "sync_events:$userId",
                    LongColumnType() to SYNC_USER_LOCK_NAMESPACE,
                ),
            explicitStatementType = StatementType.SELECT,
        ) { resultSet ->
            resultSet.next()
        }
    }

    override suspend fun findSince(
        userId: Long,
        cursor: Long,
        limit: Int,
    ): SyncPage {
        require(limit >= 1) { "Sync page limit must be positive, got $limit" }
        val rows =
            SyncEventsTable
                .select(SYNC_EVENT_COLUMNS)
                .where { (SyncEventsTable.userId eq userId) and (SyncEventsTable.id greater cursor) }
                .orderBy(SyncEventsTable.id to SortOrder.ASC)
                .limit(limit + 1)
                .toList()

        val hasMore = rows.size > limit
        val pageEvents = rows.take(limit).map { it.toSyncEvent() }
        val nextCursor = pageEvents.lastOrNull()?.id ?: cursor

        return SyncPage(events = pageEvents, nextCursor = nextCursor, hasMore = hasMore)
    }

    override suspend fun purgeOlderThan(
        cutoff: Instant,
        limit: Int,
    ): Int = purgeOlderThan(cutoff = cutoff, limit = limit, excludeUserIds = emptySet())

    override suspend fun purgeOlderThan(
        cutoff: Instant,
        limit: Int,
        excludeUserIds: Set<Long>,
    ): Int {
        require(limit > 0) { "Sync purge limit must be positive, got $limit" }
        val batchIds =
            SyncEventsTable
                .select(SyncEventsTable.id)
                .where {
                    val base = SyncEventsTable.occurredAt less cutoff
                    if (excludeUserIds.isEmpty()) base else base and (SyncEventsTable.userId notInList excludeUserIds)
                }.orderBy(SyncEventsTable.id to SortOrder.ASC)
                .limit(limit)
        return SyncEventsTable.deleteWhere { SyncEventsTable.id inSubQuery batchIds }
    }

    private companion object {
        private const val BATCH_INSERT_CHUNK_SIZE = 1_000
        private val SYNC_EVENT_COLUMNS =
            listOf(
                SyncEventsTable.id,
                SyncEventsTable.userId,
                SyncEventsTable.entityType,
                SyncEventsTable.entityId,
                SyncEventsTable.operation,
                SyncEventsTable.occurredAt,
            )
    }
}
