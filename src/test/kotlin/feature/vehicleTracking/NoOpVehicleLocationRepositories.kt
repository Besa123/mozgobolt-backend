/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking

import com.mozgobolt.feature.vehicleTracking.domain.ClaimedOutboxBatch
import com.mozgobolt.feature.vehicleTracking.domain.PendingOutboxTimestamps
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationRepository
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationStateSnapshot
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import java.time.Duration
import java.time.Instant

/** No-op [VehicleLocationRepository] for tests that do not exercise raw location history storage. */
object NoOpVehicleLocationRepository : VehicleLocationRepository {
    override suspend fun findLiveStateSnapshot(staleAfter: Duration): VehicleLocationStateSnapshot =
        VehicleLocationStateSnapshot(
            activeAssignments = emptyList(),
            latestLocations = emptyList(),
        )

    override suspend fun insertAll(updates: List<VehicleLocationUpdate>) = Unit

    override suspend fun insertAllForCurrentReferences(updates: List<VehicleLocationUpdate>): Int = 0

    override suspend fun purgeOlderThan(cutoff: Instant): Int = 0
}

/** No-op [VehicleLocationHistoryOutboxRepository] for tests that do not exercise the history outbox. */
object NoOpVehicleLocationHistoryOutboxRepository : VehicleLocationHistoryOutboxRepository {
    override suspend fun currentDatabaseTime(): Instant = Instant.now()

    override suspend fun enqueue(updates: List<VehicleLocationUpdate>) = Unit

    override suspend fun claimBatch(
        now: Instant,
        limit: Int,
    ): ClaimedOutboxBatch = ClaimedOutboxBatch(emptyList())

    override suspend fun deleteProcessed(ids: Collection<Long>): Int = 0

    override suspend fun scheduleRetry(
        ids: Collection<Long>,
        nextAttemptAt: Instant,
        failureType: String,
    ): Int = 0

    override suspend fun markFailed(
        id: Long,
        failedAt: Instant,
        failureType: String,
    ): Boolean = false

    override suspend fun purgeOlderThan(cutoff: Instant): Int = 0

    override suspend fun findOldestPendingTimestamps(): PendingOutboxTimestamps? = null
}
