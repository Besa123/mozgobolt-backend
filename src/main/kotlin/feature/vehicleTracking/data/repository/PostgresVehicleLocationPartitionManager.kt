/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.repository

import com.mozgobolt.feature.compliance.domain.ScopedLegalHolds
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationPartitionManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import javax.sql.DataSource

/** Executes `vehicle_locations` partition DDL via [VehicleLocationPartitionMaintenance] on [ioDispatcher]. */
class PostgresVehicleLocationPartitionManager(
    private val dataSource: DataSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : VehicleLocationPartitionManager {
    override suspend fun ensurePartitions(anchor: Instant?): Int =
        withContext(ioDispatcher) {
            if (anchor == null) {
                VehicleLocationPartitionMaintenance.ensurePartitions(
                    dataSource = dataSource,
                    anchor = null,
                    weeksBack = ROUTINE_WEEKS_BACK,
                    weeksAhead = VehicleLocationPartitionMaintenance.DEFAULT_WEEKS_AHEAD,
                )
            } else {
                VehicleLocationPartitionMaintenance.ensurePartitions(
                    dataSource = dataSource,
                    anchor = anchor,
                    weeksBack = 0,
                    weeksAhead = 0,
                )
            }
        }

    override suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String> =
        withContext(ioDispatcher) {
            VehicleLocationPartitionMaintenance.dropExpiredPartitions(
                dataSource = dataSource,
                retentionCutoff = retentionCutoff,
            )
        }

    override suspend fun dropExpiredPartitions(
        retentionCutoff: Instant,
        holdScope: ScopedLegalHolds,
    ): List<String> =
        withContext(ioDispatcher) {
            VehicleLocationPartitionMaintenance.dropExpiredPartitions(
                dataSource = dataSource,
                retentionCutoff = retentionCutoff,
                holdScope = holdScope,
            )
        }

    private companion object {
        // Strictly inside the 35-day partition retention window so routine runs never recreate expired partitions.
        const val ROUTINE_WEEKS_BACK = 1
    }
}
