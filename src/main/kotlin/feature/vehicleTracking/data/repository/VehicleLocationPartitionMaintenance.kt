/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.repository

import com.mozgobolt.core.database.PartitionHoldPredicate
import com.mozgobolt.core.database.PartitionMaintenanceSpec
import com.mozgobolt.core.database.PartitionMaintenanceSupport
import com.mozgobolt.core.database.SqlArrayParam
import com.mozgobolt.core.database.partitionContainsHeldRows
import com.mozgobolt.feature.compliance.domain.ScopedLegalHolds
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
        holdScope: ScopedLegalHolds = ScopedLegalHolds(),
    ): List<String> {
        if (holdScope.isEmpty) {
            return PartitionMaintenanceSupport.dropExpiredPartitions(
                dataSource = dataSource,
                spec = SPEC,
                retentionCutoff = retentionCutoff,
            )
        }
        val predicate = buildHoldCheckPredicate(holdScope)
        return PartitionMaintenanceSupport.dropExpiredPartitions(
            dataSource = dataSource,
            spec = SPEC,
            retentionCutoff = retentionCutoff,
        ) { connection, partitionName ->
            !partitionContainsHeldRows(
                connection = connection,
                spec = SPEC,
                partitionName = partitionName,
                predicate = predicate,
            )
        }
    }

    private fun buildHoldCheckPredicate(holdScope: ScopedLegalHolds): PartitionHoldPredicate {
        val conditions = mutableListOf<String>()
        val params = mutableListOf<SqlArrayParam>()
        if (holdScope.userIds.isNotEmpty()) {
            conditions += "vendor_user_id = ANY(?::bigint[])"
            params += SqlArrayParam.BigInt(holdScope.userIds)
        }
        if (holdScope.vehicleIds.isNotEmpty()) {
            conditions += "vehicle_id = ANY(?::bigint[])"
            params += SqlArrayParam.BigInt(holdScope.vehicleIds)
        }
        if (holdScope.companyIds.isNotEmpty()) {
            conditions += "vehicle_id IN (SELECT id FROM vehicles WHERE company_id = ANY(?::bigint[]))"
            params += SqlArrayParam.BigInt(holdScope.companyIds)
        }
        return PartitionHoldPredicate(
            whereSql = conditions.joinToString(separator = " OR "),
            params = params,
        )
    }
}
