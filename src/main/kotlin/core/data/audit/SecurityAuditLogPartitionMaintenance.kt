/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.audit

import com.mozgobolt.core.database.PartitionMaintenanceSpec
import com.mozgobolt.core.database.PartitionMaintenanceSupport
import java.time.Instant
import javax.sql.DataSource

/**
 * Manages monthly `security_audit_log` RANGE partitions outside Exposed transaction blocks.
 *
 * `ALTER TABLE ... DETACH PARTITION ... CONCURRENTLY` cannot execute inside a transaction block,
 * and dropping whole expired partitions avoids triggering row-level `42501` immutability errors
 * past the statutory retention window.
 */
object SecurityAuditLogPartitionMaintenance {
    const val DEFAULT_MONTHS_BACK = 1
    const val DEFAULT_MONTHS_AHEAD = 3

    private val SPEC =
        PartitionMaintenanceSpec(
            parentTableName = "security_audit_log",
            partitionNameRegex = Regex("^security_audit_log_p_\\d{6}$"),
            ensurePartitionsFunctionName = "ensure_security_audit_log_partitions",
            listExpiredPartitionsSql =
                "SELECT partition_name, detach_pending FROM list_expired_security_audit_log_partitions(?)",
        )

    suspend fun ensurePartitions(
        dataSource: DataSource,
        anchor: Instant? = null,
        monthsBack: Int = DEFAULT_MONTHS_BACK,
        monthsAhead: Int = DEFAULT_MONTHS_AHEAD,
    ): Int =
        PartitionMaintenanceSupport.ensurePartitions(
            dataSource = dataSource,
            spec = SPEC,
            anchor = anchor,
            unitsBack = monthsBack,
            unitsAhead = monthsAhead,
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
