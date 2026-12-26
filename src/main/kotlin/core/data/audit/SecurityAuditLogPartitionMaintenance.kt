/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.audit

import com.mozgobolt.core.database.PartitionHoldPredicate
import com.mozgobolt.core.database.PartitionMaintenanceSpec
import com.mozgobolt.core.database.PartitionMaintenanceSupport
import com.mozgobolt.core.database.SqlArrayParam
import com.mozgobolt.core.database.partitionContainsHeldRows
import com.mozgobolt.feature.compliance.domain.ScopedLegalHolds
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
            val userIdTexts = holdScope.userIds.map(Long::toString)
            conditions += "actor_user_id = ANY(?::bigint[])"
            params += SqlArrayParam.BigInt(holdScope.userIds)
            conditions += "(target_type = 'USER' AND target_id = ANY(?::text[]))"
            params += SqlArrayParam.Text(userIdTexts)
            conditions += "(target_type = 'COMPANY_MEMBERSHIP' AND split_part(target_id, ':', 2) = ANY(?::text[]))"
            params += SqlArrayParam.Text(userIdTexts)
        }
        if (holdScope.companyIds.isNotEmpty()) {
            val companyIdTexts = holdScope.companyIds.map(Long::toString)
            conditions += "(target_type = 'COMPANY' AND target_id = ANY(?::text[]))"
            params += SqlArrayParam.Text(companyIdTexts)
            conditions += "(target_type = 'COMPANY_MEMBERSHIP' AND split_part(target_id, ':', 1) = ANY(?::text[]))"
            params += SqlArrayParam.Text(companyIdTexts)
            conditions +=
                "(target_type = 'VEHICLE' AND " +
                "target_id IN (SELECT id::text FROM vehicles WHERE company_id = ANY(?::bigint[])))"
            params += SqlArrayParam.BigInt(holdScope.companyIds)
        }
        if (holdScope.vehicleIds.isNotEmpty()) {
            val vehicleIdTexts = holdScope.vehicleIds.map(Long::toString)
            conditions += "(target_type = 'VEHICLE' AND target_id = ANY(?::text[]))"
            params += SqlArrayParam.Text(vehicleIdTexts)
        }
        return PartitionHoldPredicate(
            whereSql = conditions.joinToString(separator = " OR "),
            params = params,
        )
    }
}
