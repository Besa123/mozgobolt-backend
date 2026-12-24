/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media

import com.mozgobolt.core.data.media.database.MediaDeletionOutboxTable
import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.core.domain.media.ClaimedMediaDeletionBatch
import com.mozgobolt.core.domain.media.IMAGE_STORAGE_KEY_MAX_LENGTH
import com.mozgobolt.core.domain.media.MediaDeletionFailure
import com.mozgobolt.core.domain.media.MediaDeletionOutboxItem
import com.mozgobolt.core.domain.media.MediaDeletionOutboxRepository
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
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
import java.time.Duration
import java.time.Instant
import java.util.UUID

private const val MAX_ENQUEUE_BATCH_SIZE = 1_000
private const val MUTATION_BATCH_SIZE = 500
private const val MAX_FAILURE_TYPE_LENGTH = 100
private const val DEFAULT_FAILURE_TYPE = "UnknownFailure"

class MediaDeletionOutboxRepositoryI : MediaDeletionOutboxRepository {
    override suspend fun currentDatabaseTime(): Instant = PostgresDatabaseClock.now()

    override suspend fun enqueue(storageKeys: List<String>) {
        val normalizedKeys =
            storageKeys
                .asSequence()
                .map(String::trim)
                .filter(String::isNotBlank)
                .distinct()
                .toList()
        if (normalizedKeys.isEmpty()) return

        normalizedKeys.forEach { key ->
            require(key.length <= IMAGE_STORAGE_KEY_MAX_LENGTH) {
                "Storage key exceeds maximum length of $IMAGE_STORAGE_KEY_MAX_LENGTH characters"
            }
        }

        val now = currentDatabaseTime()
        normalizedKeys.chunked(MAX_ENQUEUE_BATCH_SIZE).forEach { batch ->
            MediaDeletionOutboxTable.batchInsert(
                data = batch,
                shouldReturnGeneratedValues = false,
                useMultiRowValues = true,
            ) { key ->
                this[MediaDeletionOutboxTable.storageKey] = key
                this[MediaDeletionOutboxTable.attemptCount] = 0
                this[MediaDeletionOutboxTable.nextAttemptAt] = now
                this[MediaDeletionOutboxTable.createdAt] = now
            }
        }
    }

    override suspend fun claimBatch(
        limit: Int,
        now: Instant,
        leaseDuration: Duration,
    ): ClaimedMediaDeletionBatch {
        require(limit > 0) { "Media deletion outbox claim limit must be positive" }
        require(!leaseDuration.isZero && !leaseDuration.isNegative) {
            "Media deletion outbox lease duration must be positive"
        }

        val candidates =
            MediaDeletionOutboxTable
                .select(CLAIM_COLUMNS)
                .where {
                    MediaDeletionOutboxTable.failedAt.isNull() and
                        (MediaDeletionOutboxTable.nextAttemptAt lessEq now) and
                        (
                            MediaDeletionOutboxTable.leaseUntil.isNull() or
                                (MediaDeletionOutboxTable.leaseUntil lessEq now)
                        )
                }.orderBy(
                    MediaDeletionOutboxTable.nextAttemptAt to SortOrder.ASC,
                    MediaDeletionOutboxTable.id to SortOrder.ASC,
                ).limit(limit)
                .forUpdate(
                    ForUpdateOption.PostgreSQL.ForUpdate(
                        mode = ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED,
                        MediaDeletionOutboxTable,
                    ),
                ).map(ResultRow::toItem)

        if (candidates.isEmpty()) {
            return ClaimedMediaDeletionBatch(leaseToken = "", items = emptyList())
        }

        val leaseToken = UUID.randomUUID().toString()
        val leaseUntil = now.plus(leaseDuration)
        val sortedIds = candidates.map(MediaDeletionOutboxItem::id).sorted()
        val updatedCount = markClaimed(sortedIds, leaseToken, leaseUntil, now)
        check(updatedCount == candidates.size) { "Locked media deletion outbox rows were not all claimed" }
        return ClaimedMediaDeletionBatch(leaseToken = leaseToken, items = candidates)
    }

    private fun markClaimed(
        sortedIds: List<Long>,
        leaseToken: String,
        leaseUntil: Instant,
        now: Instant,
    ): Int =
        sortedIds.chunked(MUTATION_BATCH_SIZE).sumOf { idBatch ->
            MediaDeletionOutboxTable.update(
                where = {
                    (MediaDeletionOutboxTable.id inList idBatch) and
                        MediaDeletionOutboxTable.failedAt.isNull() and
                        (MediaDeletionOutboxTable.nextAttemptAt lessEq now) and
                        (
                            MediaDeletionOutboxTable.leaseUntil.isNull() or
                                (MediaDeletionOutboxTable.leaseUntil lessEq now)
                        )
                },
            ) {
                it[MediaDeletionOutboxTable.leaseToken] = leaseToken
                it[MediaDeletionOutboxTable.leaseUntil] = leaseUntil
            }
        }

    override suspend fun deleteByIds(
        ids: List<Long>,
        leaseToken: String,
    ): Int {
        if (leaseToken.isBlank()) return 0
        val distinctSortedIds = ids.distinct().sorted()
        if (distinctSortedIds.isEmpty()) return 0
        return distinctSortedIds.chunked(MUTATION_BATCH_SIZE).sumOf { idBatch ->
            MediaDeletionOutboxTable.deleteWhere {
                (MediaDeletionOutboxTable.id inList idBatch) and
                    (MediaDeletionOutboxTable.leaseToken eq leaseToken)
            }
        }
    }

    override suspend fun recordFailures(
        failures: List<MediaDeletionFailure>,
        leaseToken: String,
        now: Instant,
        maxAttempts: Int,
    ) {
        require(maxAttempts > 0) { "Media deletion maxAttempts must be positive" }
        if (failures.isEmpty() || leaseToken.isBlank()) return

        failures
            .groupBy { failure ->
                val sanitizedType =
                    failure.failureType
                        .trim()
                        .ifBlank { DEFAULT_FAILURE_TYPE }
                        .take(MAX_FAILURE_TYPE_LENGTH)
                failure.nextAttemptAt to sanitizedType
            }.forEach { (key, groupedFailures) ->
                val (nextAttemptAt, failureType) = key
                val sortedIds = groupedFailures.map(MediaDeletionFailure::id).distinct().sorted()
                applyFailureBatch(
                    FailureBatchUpdate(
                        sortedIds = sortedIds,
                        leaseToken = leaseToken,
                        now = now,
                        nextAttemptAt = nextAttemptAt,
                        failureType = failureType,
                        maxAttempts = maxAttempts,
                    ),
                )
            }
    }

    private fun applyFailureBatch(update: FailureBatchUpdate) {
        update.sortedIds.chunked(MUTATION_BATCH_SIZE).forEach { idBatch ->
            MediaDeletionOutboxTable.update(
                where = {
                    (MediaDeletionOutboxTable.id inList idBatch) and
                        (MediaDeletionOutboxTable.leaseToken eq update.leaseToken) and
                        MediaDeletionOutboxTable.failedAt.isNull() and
                        (MediaDeletionOutboxTable.attemptCount + 1 greaterEq update.maxAttempts)
                },
            ) {
                it[MediaDeletionOutboxTable.attemptCount] = MediaDeletionOutboxTable.attemptCount + 1
                it[MediaDeletionOutboxTable.nextAttemptAt] = update.nextAttemptAt
                it[MediaDeletionOutboxTable.leaseUntil] = null
                it[MediaDeletionOutboxTable.leaseToken] = null
                it[MediaDeletionOutboxTable.failedAt] = update.now
                it[MediaDeletionOutboxTable.lastFailureType] = update.failureType
            }

            MediaDeletionOutboxTable.update(
                where = {
                    (MediaDeletionOutboxTable.id inList idBatch) and
                        (MediaDeletionOutboxTable.leaseToken eq update.leaseToken) and
                        MediaDeletionOutboxTable.failedAt.isNull() and
                        (MediaDeletionOutboxTable.attemptCount + 1 less update.maxAttempts)
                },
            ) {
                it[MediaDeletionOutboxTable.attemptCount] = MediaDeletionOutboxTable.attemptCount + 1
                it[MediaDeletionOutboxTable.nextAttemptAt] = update.nextAttemptAt
                it[MediaDeletionOutboxTable.leaseUntil] = null
                it[MediaDeletionOutboxTable.leaseToken] = null
                it[MediaDeletionOutboxTable.lastFailureType] = update.failureType
            }
        }
    }

    private data class FailureBatchUpdate(
        val sortedIds: List<Long>,
        val leaseToken: String,
        val now: Instant,
        val nextAttemptAt: Instant,
        val failureType: String,
        val maxAttempts: Int,
    )

    private companion object {
        val CLAIM_COLUMNS =
            listOf(
                MediaDeletionOutboxTable.id,
                MediaDeletionOutboxTable.storageKey,
                MediaDeletionOutboxTable.attemptCount,
            )
    }
}

private fun ResultRow.toItem(): MediaDeletionOutboxItem =
    MediaDeletionOutboxItem(
        id = this[MediaDeletionOutboxTable.id].value,
        storageKey = this[MediaDeletionOutboxTable.storageKey],
        attemptCount = this[MediaDeletionOutboxTable.attemptCount],
    )
