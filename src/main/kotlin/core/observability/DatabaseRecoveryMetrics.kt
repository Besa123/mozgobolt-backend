/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.observability

/** Data-safety gauges for PostgreSQL backup/WAL recovery freshness (RPO side of the RPO/RTO pair). */
interface DatabaseRecoveryMetrics {
    /** Age of the last successful WAL archive, or `-1.0` when archiving is not active or unknown. */
    fun updateWalArchiveLag(seconds: Double)

    /** Age of the last WAL archiver failure, or `-1.0` when there has been no failure. */
    fun updateWalLastFailureAge(seconds: Double)
}

/** No-op implementation for disabled metrics and isolated unit tests. */
object NoOpDatabaseRecoveryMetrics : DatabaseRecoveryMetrics {
    override fun updateWalArchiveLag(seconds: Double) = Unit

    override fun updateWalLastFailureAge(seconds: Double) = Unit
}
