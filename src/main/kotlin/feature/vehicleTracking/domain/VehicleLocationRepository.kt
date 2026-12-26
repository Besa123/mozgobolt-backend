/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationStateSnapshot
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Persistence operations for assignment-scoped vehicle location history. */
interface VehicleLocationRepository {
    /**
     * Reads active assignments and the latest recently received location for each consented
     * assignment from one read-only repeatable-read snapshot. The cutoff and as-of time both use
     * PostgreSQL's clock so they share a time source with persisted receipt timestamps. Device
     * [recordedAt] is event metadata; server receipt time and assignment sequence define current
     * state. Callers must invoke this within the owning transaction and materialize the result.
     */
    suspend fun findLiveStateSnapshot(staleAfter: Duration): VehicleLocationStateSnapshot

    /** Persists a batch of location updates. */
    suspend fun insertAll(updates: List<VehicleLocationUpdate>)

    /**
     * Background persistence may outlive the vehicle, user, or assignment that produced a point.
     * Insert rows whose current foreign-key relationships still match and return how many stale or
     * malformed history copies were skipped.
     */
    suspend fun insertAllForCurrentReferences(updates: List<VehicleLocationUpdate>): Int

    /**
     * Deletes up to [limit] rows whose driving session ended before [cutoff], plus any unassigned
     * row whose `recordedAt` is before [cutoff]. Returns the number of rows deleted in this batch.
     */
    suspend fun purgeOlderThanBatch(
        cutoff: Instant,
        limit: Int = 1_000,
    ): Int = purgeOlderThan(cutoff)

    /**
     * Deletes up to [limit] expired rows while excluding any locations belonging to [excludeUserIds],
     * [excludeVehicleIds], or vehicles owned by [excludeCompanyIds] (used to honor active legal holds).
     */
    suspend fun purgeOlderThanBatch(
        cutoff: Instant,
        limit: Int,
        excludeUserIds: Set<Long>,
        excludeVehicleIds: Set<Long> = emptySet(),
        excludeCompanyIds: Set<Long> = emptySet(),
    ): Int = purgeOlderThanBatch(cutoff = cutoff, limit = limit)

    /**
     * Deletes every row whose driving session ended before [cutoff], plus (defensively) any row
     * with no `assignmentId` at all — shouldn't occur given ingestion's own guarantee that a
     * point is never accepted without an active assignment, but falls back to the row's own
     * `recordedAt` against the same cutoff so nothing could accumulate unboundedly even in that
     * edge case. A still-active session (`endedAt == null`) is never purged, no matter how old
     * its points are. Returns the number of rows deleted.
     */
    suspend fun purgeOlderThan(cutoff: Instant): Int

    /**
     * Deletes up to [batchLimit] `vehicle_locations` rows (both assigned and unassigned) for the
     * next queued deleted user in `user_location_erasure_queue`, removing the queue entry once 0
     * rows remain. Returns the number of deleted rows, or `null` when the queue is empty.
     */
    suspend fun eraseNextQueuedUserLocationsBatch(batchLimit: Int = 1_000): Int? = null

    /**
     * Deletes up to [batchLimit] `vehicle_locations` rows for the next queued deleted user not in
     * [excludeUserIds]. Returns the number of deleted rows, or `null` when no eligible entry exists.
     */
    suspend fun eraseNextQueuedUserLocationsBatch(
        batchLimit: Int,
        excludeUserIds: Set<Long>,
    ): Int? = eraseNextQueuedUserLocationsBatch(batchLimit)

    /** Deletes all raw location rows recorded for [assignmentId] and returns the total removed. */
    suspend fun deleteByAssignmentId(assignmentId: Long): Int = 0

    /** Returns the subset of [keys] that already exist in persisted location history. */
    suspend fun findExistingIdempotencyKeys(keys: Set<UUID>): Set<UUID> = emptySet()

    /**
     * Returns the latest persisted location for [assignmentId] within the caller's transaction,
     * or `null` when no location has been persisted for that shift yet.
     */
    suspend fun findLatestForAssignment(assignmentId: Long): VehicleLocationUpdate? = null
}
