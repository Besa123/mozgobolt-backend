/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

import com.mozgobolt.feature.compliance.domain.ScopedLegalHolds
import java.time.Instant

/**
 * Provisions upcoming weekly `vehicle_locations` partitions and detaches/drops expired ones
 * outside Exposed transaction blocks.
 */
interface VehicleLocationPartitionManager {
    /** Ensures weekly partitions exist around [anchor] (or database `now()` when `null`). */
    suspend fun ensurePartitions(anchor: Instant? = null): Int

    /** Detaches (`CONCURRENTLY`/`FINALIZE`) and drops weekly partitions whose upper bound <= [retentionCutoff]. */
    suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String>

    /**
     * Detaches (`CONCURRENTLY`/`FINALIZE`) and drops expired weekly partitions that contain no rows
     * protected by [holdScope].
     */
    suspend fun dropExpiredPartitions(
        retentionCutoff: Instant,
        holdScope: ScopedLegalHolds,
    ): List<String> = if (holdScope.isEmpty) dropExpiredPartitions(retentionCutoff) else emptyList()
}

/** No-op implementation for unit tests that do not exercise partition DDL. */
object NoOpVehicleLocationPartitionManager : VehicleLocationPartitionManager {
    override suspend fun ensurePartitions(anchor: Instant?): Int = 0

    override suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String> = emptyList()

    override suspend fun dropExpiredPartitions(
        retentionCutoff: Instant,
        holdScope: ScopedLegalHolds,
    ): List<String> = emptyList()
}
