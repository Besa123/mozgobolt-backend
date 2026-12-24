/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.media

import java.time.Duration
import java.time.Instant

/** A claimed item from the durable media-deletion outbox. */
data class MediaDeletionOutboxItem(
    /** Database row identifier. */
    val id: Long,
    /** Storage key scheduled for deletion. */
    val storageKey: String,
    /** Number of failed deletion attempts already recorded prior to this claim. */
    val attemptCount: Int,
)

/** A lease-fenced batch claimed from the media-deletion outbox. */
data class ClaimedMediaDeletionBatch(
    /** Fenced lease token guarding subsequent deletion or failure updates. */
    val leaseToken: String,
    /** Claimed outbox items ordered deterministically by `(nextAttemptAt, id)`. */
    val items: List<MediaDeletionOutboxItem>,
)

/** One failed deletion attempt to record against an active lease. */
data class MediaDeletionFailure(
    /** Database row identifier of the failed outbox item. */
    val id: Long,
    /** Next scheduled retry timestamp if not dead-lettered. */
    val nextAttemptAt: Instant,
    /** Bounded exception class name (`failure.javaClass.simpleName.take(100)`). */
    val failureType: String,
)

/** Durable outbox for deleting superseded or orphaned media objects asynchronously. */
interface MediaDeletionOutboxRepository {
    /** Reads PostgreSQL's current UTC time inside the active transaction. */
    suspend fun currentDatabaseTime(): Instant

    /** Enqueues [storageKeys] for deletion inside the caller's write transaction. */
    suspend fun enqueue(storageKeys: List<String>)

    /**
     * Claims up to [limit] due, unleased (or expired-lease) items using `FOR UPDATE SKIP LOCKED`,
     * stamping a fresh fencing `leaseToken` and `lease_until = now + leaseDuration`.
     */
    suspend fun claimBatch(
        limit: Int,
        now: Instant,
        leaseDuration: Duration,
    ): ClaimedMediaDeletionBatch

    /** Deletes completed outbox rows matching [ids] only if still fenced by [leaseToken]. */
    suspend fun deleteByIds(
        ids: List<Long>,
        leaseToken: String,
    ): Int

    /**
     * Records a batch of failed deletion attempts fenced by [leaseToken], clearing the lease,
     * incrementing `attempt_count`, scheduling [MediaDeletionFailure.nextAttemptAt], and
     * quarantining rows with `failed_at = now` once `attempt_count + 1 >= maxAttempts`.
     */
    suspend fun recordFailures(
        failures: List<MediaDeletionFailure>,
        leaseToken: String,
        now: Instant,
        maxAttempts: Int,
    )
}
