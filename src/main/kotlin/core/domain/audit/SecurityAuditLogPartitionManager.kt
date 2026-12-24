/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.audit

import java.time.Instant

/**
 * Provisions upcoming monthly `security_audit_log` partitions and detaches/drops expired ones
 * outside Exposed transaction blocks.
 */
interface SecurityAuditLogPartitionManager {
    /** Ensures monthly partitions exist around [anchor] (or database `now()` when `null`). */
    suspend fun ensurePartitions(anchor: Instant? = null): Int

    /** Detaches (`CONCURRENTLY`/`FINALIZE`) and drops monthly partitions whose upper bound <= [retentionCutoff]. */
    suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String>
}

/** No-op implementation for unit tests that do not exercise partition DDL. */
object NoOpSecurityAuditLogPartitionManager : SecurityAuditLogPartitionManager {
    override suspend fun ensurePartitions(anchor: Instant?): Int = 0

    override suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String> = emptyList()
}
