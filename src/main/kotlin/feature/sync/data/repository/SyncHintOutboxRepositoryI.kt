/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.data.repository

import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.core.observability.currentCorrelationId
import com.mozgobolt.feature.sync.data.database.SyncHintOutboxTable
import com.mozgobolt.feature.sync.domain.SyncHintOutboxRepository
import com.mozgobolt.feature.sync.domain.model.SyncEvent
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget
import com.mozgobolt.feature.sync.domain.model.SyncHintOutboxDelivery
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant
import java.util.UUID

private const val OUTBOX_ENQUEUE_BATCH_SIZE = 500
private const val OUTBOX_CLAIM_UPDATE_BATCH_SIZE = 500

private data class SyncHintOutboxWrite(
    val userId: Long,
    val eventId: Long,
    val target: SyncHintDeliveryTarget,
)

class SyncHintOutboxRepositoryI : SyncHintOutboxRepository {
    override suspend fun currentDatabaseTime(): Instant = PostgresDatabaseClock.now()

    override suspend fun enqueue(
        events: List<SyncEvent>,
        targets: Set<SyncHintDeliveryTarget>,
    ) {
        val orderedTargets = targets.sortedBy { it.name }
        val writes =
            events
                .sortedBy(SyncEvent::userId)
                .flatMap { event ->
                    orderedTargets.map { target ->
                        SyncHintOutboxWrite(
                            userId = event.userId,
                            eventId = event.id,
                            target = target,
                        )
                    }
                }

        if (writes.isEmpty()) return

        val correlationId = currentCorrelationId()?.value
        val databaseNow = currentDatabaseTime()
        writes.chunked(OUTBOX_ENQUEUE_BATCH_SIZE).forEach { batch ->
            SyncHintOutboxTable.batchInsert(
                data = batch,
                ignore = true,
                shouldReturnGeneratedValues = false,
                useMultiRowValues = true,
            ) { write ->
                this[SyncHintOutboxTable.userId] = write.userId
                this[SyncHintOutboxTable.eventId] = write.eventId
                this[SyncHintOutboxTable.target] = write.target
                this[SyncHintOutboxTable.createdAt] = databaseNow
                this[SyncHintOutboxTable.correlationId] = correlationId
                this[SyncHintOutboxTable.attemptCount] = 0
                this[SyncHintOutboxTable.nextAttemptAt] = databaseNow
            }
        }
    }

    override suspend fun claimBatch(
        now: Instant,
        leaseUntil: Instant,
        targets: Set<SyncHintDeliveryTarget>,
        limit: Int,
    ): List<SyncHintOutboxDelivery> {
        require(limit > 0) { "Sync hint outbox batch limit must be positive" }
        require(leaseUntil > now) { "Sync hint outbox lease must expire after claim time" }
        if (targets.isEmpty()) return emptyList()

        val candidates =
            SyncHintOutboxTable
                .select(
                    SyncHintOutboxTable.id,
                    SyncHintOutboxTable.userId,
                    SyncHintOutboxTable.eventId,
                    SyncHintOutboxTable.target,
                    SyncHintOutboxTable.correlationId,
                    SyncHintOutboxTable.attemptCount,
                ).where {
                    SyncHintOutboxTable.failedAt.isNull() and
                        (SyncHintOutboxTable.nextAttemptAt lessEq now) and
                        (SyncHintOutboxTable.target inList targets) and
                        (
                            SyncHintOutboxTable.leaseUntil.isNull() or
                                (SyncHintOutboxTable.leaseUntil lessEq now)
                        )
                }.orderBy(
                    SyncHintOutboxTable.nextAttemptAt to SortOrder.ASC,
                    SyncHintOutboxTable.id to SortOrder.ASC,
                ).limit(limit)
                .forUpdate(
                    ForUpdateOption.PostgreSQL.ForUpdate(
                        mode = ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED,
                        SyncHintOutboxTable,
                    ),
                ).toList()

        if (candidates.isEmpty()) return emptyList()

        val leaseToken = UUID.randomUUID().toString()
        val candidateIds = candidates.map { it[SyncHintOutboxTable.id].value }
        val updated = markClaimed(candidateIds, leaseToken, leaseUntil, now)
        check(updated == candidates.size) { "Locked sync hint outbox rows were not all claimed" }

        return candidates.map { row ->
            SyncHintOutboxDelivery(
                id = row[SyncHintOutboxTable.id].value,
                userId = row[SyncHintOutboxTable.userId],
                eventId = row[SyncHintOutboxTable.eventId],
                target = row[SyncHintOutboxTable.target],
                leaseToken = leaseToken,
                attemptCount = row[SyncHintOutboxTable.attemptCount] + 1,
                correlationId = row[SyncHintOutboxTable.correlationId],
            )
        }
    }

    private fun markClaimed(
        candidateIds: List<Long>,
        leaseToken: String,
        leaseUntil: Instant,
        now: Instant,
    ): Int =
        candidateIds.chunked(OUTBOX_CLAIM_UPDATE_BATCH_SIZE).sumOf { idBatch ->
            SyncHintOutboxTable.update(
                where = {
                    (SyncHintOutboxTable.id inList idBatch) and
                        SyncHintOutboxTable.failedAt.isNull() and
                        (SyncHintOutboxTable.nextAttemptAt lessEq now) and
                        (
                            SyncHintOutboxTable.leaseUntil.isNull() or
                                (SyncHintOutboxTable.leaseUntil lessEq now)
                        )
                },
            ) {
                it[SyncHintOutboxTable.attemptCount] = SyncHintOutboxTable.attemptCount + 1
                it[SyncHintOutboxTable.leaseUntil] = leaseUntil
                it[SyncHintOutboxTable.leaseToken] = leaseToken
            }
        }

    override suspend fun markAttempted(
        id: Long,
        leaseToken: String,
        now: Instant,
    ): Boolean =
        SyncHintOutboxTable.deleteWhere {
            (SyncHintOutboxTable.id eq id) and
                (SyncHintOutboxTable.leaseToken eq leaseToken) and
                (SyncHintOutboxTable.leaseUntil greater now) and
                SyncHintOutboxTable.failedAt.isNull()
        } == 1

    override suspend fun scheduleRetry(
        id: Long,
        leaseToken: String,
        now: Instant,
        nextAttemptAt: Instant,
        failureType: String,
    ): Boolean =
        SyncHintOutboxTable.update(
            where = {
                (SyncHintOutboxTable.id eq id) and
                    (SyncHintOutboxTable.leaseToken eq leaseToken) and
                    (SyncHintOutboxTable.leaseUntil greater now) and
                    SyncHintOutboxTable.failedAt.isNull()
            },
        ) {
            it[SyncHintOutboxTable.nextAttemptAt] = nextAttemptAt
            it[SyncHintOutboxTable.leaseUntil] = null
            it[SyncHintOutboxTable.leaseToken] = null
            it[SyncHintOutboxTable.lastFailureType] = failureType
        } == 1

    override suspend fun markFailed(
        id: Long,
        leaseToken: String,
        now: Instant,
        failedAt: Instant,
        failureType: String,
    ): Boolean =
        SyncHintOutboxTable.update(
            where = {
                (SyncHintOutboxTable.id eq id) and
                    (SyncHintOutboxTable.leaseToken eq leaseToken) and
                    (SyncHintOutboxTable.leaseUntil greater now) and
                    SyncHintOutboxTable.failedAt.isNull()
            },
        ) {
            it[SyncHintOutboxTable.failedAt] = failedAt
            it[SyncHintOutboxTable.leaseUntil] = null
            it[SyncHintOutboxTable.leaseToken] = null
            it[SyncHintOutboxTable.lastFailureType] = failureType
        } == 1

    override suspend fun purgeFailedBefore(cutoff: Instant): Int {
        val batchIds =
            SyncHintOutboxTable
                .select(SyncHintOutboxTable.id)
                .where { SyncHintOutboxTable.failedAt less cutoff }
                .orderBy(SyncHintOutboxTable.id to SortOrder.ASC)
                .limit(FAILED_PURGE_BATCH_LIMIT)
        return SyncHintOutboxTable.deleteWhere {
            SyncHintOutboxTable.id inSubQuery batchIds
        }
    }

    private companion object {
        private const val FAILED_PURGE_BATCH_LIMIT = 500
    }
}
