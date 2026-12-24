/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

/** Operational measurements for telemetry ingestion, proximity alerts, the live map, and history. */
interface VehicleTrackingMetrics :
    TelemetryMetrics,
    ProximityMetrics,
    LiveMapMetrics

/** No-op implementation for disabled metrics and isolated unit tests. */
object NoOpVehicleTrackingMetrics : VehicleTrackingMetrics {
    override fun recordTelemetryPreparation(elapsedNanos: Long) = Unit

    override fun recordTelemetryPostCommit(elapsedNanos: Long) = Unit

    override fun recordProximityAlertEvaluation(elapsedNanos: Long) = Unit

    override fun recordProximityCandidateLookup(elapsedNanos: Long) = Unit

    override fun recordProximityCandidatePartition(elapsedNanos: Long) = Unit

    override fun recordProximityStateChunk(elapsedNanos: Long) = Unit

    override fun recordProximityNotificationDispatch(elapsedNanos: Long) = Unit

    override fun recordProximityAlertDropped() = Unit

    override fun recordHistoryPointsStaged(stagedPoints: Int) = Unit

    override fun recordHistoryPointsSkipped(skippedPoints: Int) = Unit

    override fun recordHistoryOutboxPointsFailed(failedPoints: Int) = Unit

    override fun recordHistoryBatchRetry() = Unit

    override fun recordHistoryBatchFlush(
        persistedPoints: Int,
        elapsedNanos: Long,
    ) = Unit

    override fun updateHistoryOutboxLag(
        processingLagSeconds: Double,
        eventTimeLagSeconds: Double,
    ) = Unit

    override fun recordLiveMapPublication(
        updateCount: Int,
        acceptedUpdateCount: Int,
        subscriberCandidates: Int,
        elapsedNanos: Long,
    ) = Unit

    override fun recordRelayPublishDropped() = Unit

    override fun liveMapSubscriberOpened() = Unit

    override fun liveMapSubscriberClosed() = Unit
}
