/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehiclePing.domain

import com.mozgobolt.feature.vehiclePing.domain.model.VehiclePing
import java.time.Instant

/** Persistence operations for ping cooldown state. */
interface VehiclePingRepository {
    /** Returns PostgreSQL's authoritative time within the caller's active transaction. */
    suspend fun currentDatabaseTime(): Instant

    /** `null` if this buyer has never pinged this vehicle before. */
    suspend fun lastSentAt(
        vehicleId: Long,
        buyerUserId: Long,
    ): Instant?

    /** Counts pings sent to [vehicleId] strictly after [since]. */
    suspend fun countRecentPingsForVehicle(
        vehicleId: Long,
        since: Instant,
    ): Long = 0L

    /** Upserts this buyer/vehicle pair's single cooldown-state row and returns its latest state. */
    suspend fun recordLatest(
        vehicleId: Long,
        buyerUserId: Long,
        sentAt: Instant,
    ): VehiclePing

    /** Removes up to [limit] ping-state rows older than [cutoff] and returns the number removed. */
    suspend fun purgeOlderThanBatch(
        cutoff: Instant,
        limit: Int = 1_000,
    ): Int = purgeOlderThan(cutoff)

    /** Removes up to [limit] ping-state rows older than [cutoff], skipping rows covered by legal holds. */
    suspend fun purgeOlderThanBatch(
        cutoff: Instant,
        limit: Int,
        excludeUserIds: Set<Long>,
        excludeVehicleIds: Set<Long> = emptySet(),
        excludeCompanyIds: Set<Long> = emptySet(),
    ): Int = purgeOlderThanBatch(cutoff = cutoff, limit = limit)

    /** Removes ping-state rows older than [cutoff] and returns the number removed. */
    suspend fun purgeOlderThan(cutoff: Instant): Int
}
