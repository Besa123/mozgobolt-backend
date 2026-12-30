/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync

import com.mozgobolt.feature.sync.domain.SyncHintOutboxRepository
import com.mozgobolt.feature.sync.domain.model.SyncEvent
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget
import com.mozgobolt.feature.sync.domain.model.SyncHintOutboxDelivery
import java.time.Instant

/** No-op [SyncHintOutboxRepository] for tests that do not enable external sync hint targets. */
object NoOpSyncHintOutboxRepository : SyncHintOutboxRepository {
    override suspend fun currentDatabaseTime(): Instant = Instant.now()

    override suspend fun enqueue(
        events: List<SyncEvent>,
        targets: Set<SyncHintDeliveryTarget>,
    ) = Unit

    override suspend fun claimBatch(
        now: Instant,
        leaseUntil: Instant,
        targets: Set<SyncHintDeliveryTarget>,
        limit: Int,
    ): List<SyncHintOutboxDelivery> = emptyList()

    override suspend fun markAttempted(
        id: Long,
        leaseToken: String,
        now: Instant,
    ): Boolean = false

    override suspend fun scheduleRetry(
        id: Long,
        leaseToken: String,
        now: Instant,
        nextAttemptAt: Instant,
        failureType: String,
    ): Boolean = false

    override suspend fun markFailed(
        id: Long,
        leaseToken: String,
        now: Instant,
        failedAt: Instant,
        failureType: String,
    ): Boolean = false

    override suspend fun purgeFailedBefore(cutoff: Instant): Int = 0
}
