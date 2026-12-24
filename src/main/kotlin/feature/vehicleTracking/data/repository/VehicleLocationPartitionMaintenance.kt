/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.repository

import com.mozgobolt.core.database.PartitionMaintenanceSpec
import com.mozgobolt.core.database.PartitionMaintenanceSupport
import java.time.Instant
import javax.sql.DataSource

/**
 * Manages weekly `vehicle_locations` RANGE partitions outside Exposed transaction blocks.
 *
 * `ALTER TABLE ... DETACH PARTITION ... CONCURRENTLY` cannot execute inside a transaction block,
 * so both helpers borrow a JDBC connection and run with `autoCommit = true`.
 */
object VehicleLocationPartitionMaintenance {
    const val DEFAULT_WEEKS_BACK = 10
    const val DEFAULT_WEEKS_AHEAD = 4

    private val SPEC =
        PartitionMaintenanceSpec(
            parentTableName = "vehicle_locations",
            partitionNameRegex = Regex("^vehicle_locations_p_\\d{8}$"),
            ensurePartitionsFunctionName = "ensure_vehicle_locations_partitions",
            listExpiredPartitionsSql =
                "SELECT partition_name, detach_pending FROM list_expired_vehicle_locations_partitions(?)",
        )

    suspend fun ensurePartitions(
        dataSource: DataSource,
        anchor: Instant? = null,
        weeksBack: Int = DEFAULT_WEEKS_BACK,
        weeksAhead: Int = DEFAULT_WEEKS_AHEAD,
    ): Int =
        PartitionMaintenanceSupport.ensurePartitions(
            dataSource = dataSource,
            spec = SPEC,
            anchor = anchor,
            unitsBack = weeksBack,
            unitsAhead = weeksAhead,
        )

    suspend fun dropExpiredPartitions(
        dataSource: DataSource,
        retentionCutoff: Instant,
    ): List<String> =
        PartitionMaintenanceSupport.dropExpiredPartitions(
            dataSource = dataSource,
            spec = SPEC,
            retentionCutoff = retentionCutoff,
        )
}
