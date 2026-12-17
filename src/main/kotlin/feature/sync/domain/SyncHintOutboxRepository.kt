/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.domain

import com.mozgobolt.feature.sync.domain.model.SyncEvent
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget
import com.mozgobolt.feature.sync.domain.model.SyncHintOutboxDelivery
import java.time.Instant

/**
 * Transactional outbox for external sync wake-up attempts.
 * Lease, retry, and retention timestamps use [currentDatabaseTime].
 */
interface SyncHintOutboxRepository {
    /** Returns PostgreSQL's authoritative time; call within the active transaction. */
    suspend fun currentDatabaseTime(): Instant

    /** Enqueues one delivery per target for each event in the transaction that recorded them. */
    suspend fun enqueue(
        events: List<SyncEvent>,
        targets: Set<SyncHintDeliveryTarget>,
    )

    /**
     * Claims pending deliveries for [targets] until [leaseUntil], excluding rows currently leased
     * by another worker. Rows for unconfigured targets remain pending for a worker that supports
     * them. [now] and [leaseUntil] must be derived from [currentDatabaseTime].
     */
    suspend fun claimBatch(
        now: Instant,
        leaseUntil: Instant,
        targets: Set<SyncHintDeliveryTarget>,
        limit: Int,
    ): List<SyncHintOutboxDelivery>

    /** Removes a delivery after its best-effort transport attempt if [leaseToken] is still current. */
    suspend fun markAttempted(
        id: Long,
        leaseToken: String,
        now: Instant,
    ): Boolean

    /** Reschedules a transient failure if [leaseToken] is still current. */
    suspend fun scheduleRetry(
        id: Long,
        leaseToken: String,
        now: Instant,
        nextAttemptAt: Instant,
        failureType: String,
    ): Boolean

    /** Stops retrying a permanently failed or exhausted delivery if [leaseToken] is current. */
    suspend fun markFailed(
        id: Long,
        leaseToken: String,
        now: Instant,
        failedAt: Instant,
        failureType: String,
    ): Boolean

    /** Removes terminal failure records older than [cutoff]. */
    suspend fun purgeFailedBefore(cutoff: Instant): Int
}
