/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

/** Operational measurements for telemetry ingestion, the live map, and telemetry history. */
interface VehicleTrackingMetrics {
    /** Records one telemetry preparation duration, before the idempotent write commits. */
    fun recordTelemetryPreparation(elapsedNanos: Long)

    /** Records one post-commit telemetry publication duration. */
    fun recordTelemetryPostCommit(elapsedNanos: Long)

    /** Records one proximity-alert batch evaluation duration. */
    fun recordProximityAlertEvaluation(elapsedNanos: Long)

    /** Records the database-backed lookup of saved-location candidates for one company. */
    fun recordProximityCandidateLookup(elapsedNanos: Long)

    /** Records distance classification for one telemetry point chunk. */
    fun recordProximityCandidatePartition(elapsedNanos: Long)

    /** Records the state transaction, including its point savepoints and commit. */
    fun recordProximityStateChunk(elapsedNanos: Long)

    /** Records post-commit device lookup and push delivery for one state chunk. */
    fun recordProximityNotificationDispatch(elapsedNanos: Long)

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

    /**
     * Records updates and per-connection candidates in the query groups reached by one live-map
     * publish call. Identical viewports share one radius filter.
     *
     * @param updateCount positive number of submitted updates
     * @param acceptedUpdateCount accepted updates, between zero and [updateCount]
     * @param subscriberCandidates non-negative number of connections in candidate query groups
     * @param elapsedNanos non-negative duration of the publish call
     */
    fun recordLiveMapPublication(
        updateCount: Int,
        acceptedUpdateCount: Int,
        subscriberCandidates: Int,
        elapsedNanos: Long,
    )

    /** Records a relay message dropped because the bounded cross-instance publisher could not accept it. */
    fun recordRelayPublishDropped()

    /** Records a live-map subscription opening on this instance. */
    fun liveMapSubscriberOpened()

    /** Records a live-map subscription closing on this instance. */
    fun liveMapSubscriberClosed()
}

/** No-op implementation for disabled metrics and isolated unit tests. */
object NoOpVehicleTrackingMetrics : VehicleTrackingMetrics {
    override fun recordTelemetryPreparation(elapsedNanos: Long) = Unit

    override fun recordTelemetryPostCommit(elapsedNanos: Long) = Unit

    override fun recordProximityAlertEvaluation(elapsedNanos: Long) = Unit

    override fun recordProximityCandidateLookup(elapsedNanos: Long) = Unit

    override fun recordProximityCandidatePartition(elapsedNanos: Long) = Unit

    override fun recordProximityStateChunk(elapsedNanos: Long) = Unit

    override fun recordProximityNotificationDispatch(elapsedNanos: Long) = Unit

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
