/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.audit

import com.mozgobolt.core.domain.audit.SecurityAuditLogPartitionManager
import com.mozgobolt.feature.compliance.domain.ScopedLegalHolds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import javax.sql.DataSource

/** Executes `security_audit_log` partition DDL via [SecurityAuditLogPartitionMaintenance] on [ioDispatcher]. */
class PostgresSecurityAuditLogPartitionManager(
    private val dataSource: DataSource,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SecurityAuditLogPartitionManager {
    override suspend fun ensurePartitions(anchor: Instant?): Int =
        withContext(ioDispatcher) {
            if (anchor == null) {
                SecurityAuditLogPartitionMaintenance.ensurePartitions(
                    dataSource = dataSource,
                    anchor = null,
                    monthsBack = ROUTINE_MONTHS_BACK,
                    monthsAhead = SecurityAuditLogPartitionMaintenance.DEFAULT_MONTHS_AHEAD,
                )
            } else {
                SecurityAuditLogPartitionMaintenance.ensurePartitions(
                    dataSource = dataSource,
                    anchor = anchor,
                    monthsBack = 0,
                    monthsAhead = 0,
                )
            }
        }

    override suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String> =
        withContext(ioDispatcher) {
            SecurityAuditLogPartitionMaintenance.dropExpiredPartitions(
                dataSource = dataSource,
                retentionCutoff = retentionCutoff,
            )
        }

    override suspend fun dropExpiredPartitions(
        retentionCutoff: Instant,
        holdScope: ScopedLegalHolds,
    ): List<String> =
        withContext(ioDispatcher) {
            SecurityAuditLogPartitionMaintenance.dropExpiredPartitions(
                dataSource = dataSource,
                retentionCutoff = retentionCutoff,
                holdScope = holdScope,
            )
        }

    private companion object {
        // Strictly inside the 365-day retention window so routine runs never recreate expired partitions.
        const val ROUTINE_MONTHS_BACK = 0
    }
}
