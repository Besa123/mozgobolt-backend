/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.domain

import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncEvent
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.sync.domain.model.SyncPage
import java.time.Instant

/** Persistence operations for the synchronization change log. */
interface SyncRepository {
    /** Returns PostgreSQL's authoritative time within the caller's active transaction. */
    suspend fun currentDatabaseTime(): Instant = Instant.now()

    /** Persists a single entity change and returns its generated event. */
    suspend fun record(
        userId: Long,
        entityType: SyncEntityType,
        entityId: Long,
        operation: SyncOperation,
        originDeviceId: String? = null,
    ): SyncEvent

    /** Persists a batch of entity changes in commit-ordered sequence and returns the generated events. */
    suspend fun recordAll(changes: List<SyncChange>): List<SyncEvent> =
        changes.map { change ->
            record(
                userId = change.userId,
                entityType = change.entityType,
                entityId = change.entityId,
                operation = change.operation,
                originDeviceId = change.originDeviceId,
            )
        }

    /** Loads a page of events after [cursor], returning at most [limit] rows. */
    suspend fun findSince(
        userId: Long,
        cursor: Long,
        limit: Int,
    ): SyncPage

    /** Deletes up to [limit] sync events older than [cutoff] and returns the number removed. */
    suspend fun purgeOlderThan(
        cutoff: Instant,
        limit: Int = 1_000,
    ): Int = 0

    /**
     * Deletes up to [limit] sync events older than [cutoff] while excluding [excludeUserIds] under
     * active legal holds.
     */
    suspend fun purgeOlderThan(
        cutoff: Instant,
        limit: Int,
        excludeUserIds: Set<Long>,
    ): Int =
        if (excludeUserIds.isEmpty()) {
            purgeOlderThan(cutoff = cutoff, limit = limit)
        } else {
            throw UnsupportedOperationException("This SyncRepository does not support legal-hold user exclusions")
        }
}
