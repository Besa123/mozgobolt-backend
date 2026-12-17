/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

/** Operational measurements for telemetry ingestion and asynchronous history persistence. */
interface TelemetryMetrics {
    /** Records one telemetry preparation duration, before the idempotent write commits. */
    fun recordTelemetryPreparation(elapsedNanos: Long)

    /** Records one post-commit telemetry publication duration. */
    fun recordTelemetryPostCommit(elapsedNanos: Long)

    /** Records validated telemetry points staged durably for asynchronous history persistence. */
    fun recordHistoryPointsStaged(stagedPoints: Int)

    /** Records history points discarded because their assignment references were no longer valid. */
    fun recordHistoryPointsSkipped(skippedPoints: Int)

    /** Records history points retained in the outbox after a permanent database constraint failure. */
    fun recordHistoryOutboxPointsFailed(failedPoints: Int)

    /** Records an outbox point batch deferred after a transient database failure. */
    fun recordHistoryBatchRetry()

    /** Records one outbox processing attempt and the number of points persisted. */
    fun recordHistoryBatchFlush(
        persistedPoints: Int,
        elapsedNanos: Long,
    )

    /** Updates the processing-time and event-time lag gauges for pending history outbox rows. */
    fun updateHistoryOutboxLag(
        processingLagSeconds: Double,
        eventTimeLagSeconds: Double,
    )
}
