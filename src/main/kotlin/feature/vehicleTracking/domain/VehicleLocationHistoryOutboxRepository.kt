/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import java.time.Instant
import java.util.UUID

/**
 * Claimed outbox batch together with the number of malformed rows quarantined during claim.
 *
 * @property points Valid claimed outbox points ready for persistence.
 * @property quarantinedCount Number of malformed rows marked failed during claim.
 */
data class ClaimedOutboxBatch(
    val points: List<VehicleLocationHistoryOutboxPoint>,
    val quarantinedCount: Int = 0,
)

/** Durable staging for validated telemetry points before they are copied to vehicle history. */
interface VehicleLocationHistoryOutboxRepository {
    /** Returns PostgreSQL's authoritative time; call within the active transaction. */
    suspend fun currentDatabaseTime(): Instant

    /**
     * Stages all [updates] in the transaction that reserved their assignment sequences.
     * Empty batches are valid and do not create rows.
     */
    suspend fun enqueue(updates: List<VehicleLocationUpdate>)

    /**
     * Locks due points until the caller's transaction ends. PostgreSQL workers use
     * `SKIP LOCKED` so concurrent app instances can drain independent batches.
     */
    suspend fun claimBatch(
        now: Instant,
        limit: Int,
    ): ClaimedOutboxBatch

    /**
     * Re-claims a bounded subset of due points by [ids] using `SKIP LOCKED` for micro-transaction
     * isolation when an outer batch exceeds its savepoint budget.
     */
    suspend fun claimByIds(
        ids: Collection<Long>,
        now: Instant,
    ): List<VehicleLocationHistoryOutboxPoint> = emptyList()

    /** Removes points that were persisted or rejected as stale by the history repository. */
    suspend fun deleteProcessed(ids: Collection<Long>): Int

    /** Delays transiently failed points without releasing their history payload. */
    suspend fun scheduleRetry(
        ids: Collection<Long>,
        nextAttemptAt: Instant,
        failureType: String,
    ): Int

    /** Retains a permanently invalid point for investigation without blocking later points. */
    suspend fun markFailed(
        id: Long,
        failedAt: Instant,
        failureType: String,
    ): Boolean

    /** Deletes up to [limit] staged points for sessions that ended before [cutoff]. */
    suspend fun purgeOlderThanBatch(
        cutoff: Instant,
        limit: Int = 1_000,
    ): Int = purgeOlderThan(cutoff)

    /**
     * Deletes up to [limit] staged points while excluding rows for [excludeUserIds],
     * [excludeVehicleIds], or vehicles owned by [excludeCompanyIds].
     */
    suspend fun purgeOlderThanBatch(
        cutoff: Instant,
        limit: Int,
        excludeUserIds: Set<Long>,
        excludeVehicleIds: Set<Long> = emptySet(),
        excludeCompanyIds: Set<Long> = emptySet(),
    ): Int = purgeOlderThanBatch(cutoff = cutoff, limit = limit)

    /** Deletes staged points for sessions that ended before [cutoff]. */
    suspend fun purgeOlderThan(cutoff: Instant): Int

    /** Deletes all staged outbox rows for [assignmentId] and returns the number removed. */
    suspend fun deleteByAssignmentId(assignmentId: Long): Int = 0

    /** Returns the oldest pending (`failedAt IS NULL`) timestamps, or `null` when empty. */
    suspend fun findOldestPendingTimestamps(): PendingOutboxTimestamps?

    /** Returns the subset of [keys] that already exist in the history outbox. */
    suspend fun findExistingIdempotencyKeys(keys: Set<UUID>): Set<UUID> = emptySet()
}

/** Oldest pending outbox timestamps used for queue-age observability. */
data class PendingOutboxTimestamps(
    /** Creation timestamp of the oldest pending outbox row. */
    val oldestCreatedAt: Instant,
    /** Device-recorded timestamp of the oldest pending outbox row. */
    val oldestRecordedAt: Instant,
)

/** A claimable history-outbox point with the sequence of attempts made so far. */
data class VehicleLocationHistoryOutboxPoint(
    /** The outbox row identifier. */
    val id: Long,
    /** The location update to persist into partitioned history. */
    val update: VehicleLocationUpdate,
    /** How many attempts have already failed for this point. */
    val attemptCount: Int,
    /** Correlation ID of the telemetry request that staged this point, when known. */
    val correlationId: String? = null,
)
