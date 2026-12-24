/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingMetrics
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.DistributionSummary
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.function.ToDoubleFunction
import kotlin.time.TimeMark
import kotlin.time.TimeSource

class MicrometerVehicleTrackingMetrics(
    registry: MeterRegistry,
) : VehicleTrackingMetrics {
    private val telemetryPreparation =
        Timer
            .builder("mozgobolt.vehicle_tracking.telemetry.preparation")
            .description("Duration of preparing a telemetry batch before the idempotent write commits")
            .publishPercentileHistogram()
            .register(registry)
    private val telemetryPostCommit =
        Timer
            .builder("mozgobolt.vehicle_tracking.telemetry.post_commit")
            .description("Duration of publishing a telemetry batch after the idempotent write commits")
            .publishPercentileHistogram()
            .register(registry)
    private val proximityAlertEvaluation =
        Timer
            .builder("mozgobolt.vehicle_tracking.telemetry.proximity_alert.evaluation")
            .description("Duration of evaluating proximity alerts for one telemetry batch")
            .publishPercentileHistogram()
            .register(registry)
    private val proximityCandidateLookup =
        Timer
            .builder("mozgobolt.vehicle_tracking.telemetry.proximity_alert.candidate_lookup")
            .description("Duration of loading saved-location candidates for one company")
            .publishPercentileHistogram()
            .register(registry)
    private val proximityCandidatePartition =
        Timer
            .builder("mozgobolt.vehicle_tracking.telemetry.proximity_alert.candidate_partition")
            .description("Duration of classifying saved locations for one telemetry point chunk")
            .publishPercentileHistogram()
            .register(registry)
    private val proximityStateChunk =
        Timer
            .builder("mozgobolt.vehicle_tracking.telemetry.proximity_alert.state_chunk")
            .description("Duration of one proximity state transaction, including savepoints and commit")
            .publishPercentileHistogram()
            .register(registry)
    private val proximityNotificationDispatch =
        Timer
            .builder("mozgobolt.vehicle_tracking.telemetry.proximity_alert.notification_dispatch")
            .description("Duration of post-commit device lookup and push delivery for one chunk")
            .publishPercentileHistogram()
            .register(registry)
    private val stagedHistoryPoints =
        Counter
            .builder("mozgobolt.vehicle_tracking.telemetry.history.outbox.points.staged")
            .description("Validated telemetry history points staged durably for asynchronous persistence")
            .register(registry)
    private val skippedHistoryPoints =
        Counter
            .builder("mozgobolt.vehicle_tracking.telemetry.history.points.skipped")
            .description("Staged telemetry history points discarded because their assignment references were stale")
            .register(registry)
    private val failedHistoryOutboxPoints =
        Counter
            .builder("mozgobolt.vehicle_tracking.telemetry.history.outbox.points.failed")
            .description("History outbox points retained after a permanent database constraint failure")
            .register(registry)
    private val historyBatchRetries =
        Counter
            .builder("mozgobolt.vehicle_tracking.telemetry.history.batch.retries")
            .description("Failed telemetry history flushes that will be retried on the next writer interval")
            .register(registry)
    private val persistedHistoryPoints =
        Counter
            .builder("mozgobolt.vehicle_tracking.telemetry.history.points.persisted")
            .description("Telemetry history points persisted to PostgreSQL")
            .register(registry)
    private val persistedPointsPerHistoryFlush =
        DistributionSummary
            .builder("mozgobolt.vehicle_tracking.telemetry.history.batch.flush.points")
            .description("Number of telemetry history points persisted in one writer flush")
            .publishPercentileHistogram()
            .register(registry)
    private val historyBatchFlush =
        Timer
            .builder("mozgobolt.vehicle_tracking.telemetry.history.batch.flush")
            .description("Duration of a telemetry history writer iteration")
            .publishPercentileHistogram()
            .register(registry)
    private val submittedLiveMapUpdates =
        Counter
            .builder("mozgobolt.vehicle_tracking.live_map.updates.submitted")
            .description("Location updates considered by the local live-map hub")
            .register(registry)
    private val acceptedLiveMapUpdates =
        Counter
            .builder("mozgobolt.vehicle_tracking.live_map.updates.accepted")
            .description("Location updates accepted by the local live-map hub")
            .register(registry)
    private val liveMapSubscriberCandidates =
        Counter
            .builder("mozgobolt.vehicle_tracking.live_map.subscriber.candidates")
            .description("Connections in candidate query groups reached during local live-map fan-out")
            .register(registry)
    private val liveMapPublish =
        Timer
            .builder("mozgobolt.vehicle_tracking.live_map.publish")
            .description("Duration of applying and fanning out one local live-map publish call")
            .register(registry)
    private val droppedRelayPublications =
        Counter
            .builder("mozgobolt.vehicle_tracking.live_map.relay.publish.dropped")
            .description("Relay messages dropped because the bounded cross-instance publisher could not accept them")
            .register(registry)
    private val droppedProximityAlerts =
        Counter
            .builder("mozgobolt.vehicle_tracking.proximity.alerts.dropped")
            .description("Proximity-alert batches dropped because the bounded async dispatcher queue was full")
            .register(registry)
    private val activeLiveMapSubscribers = AtomicInteger()
    private val lastWriterFlushAt = AtomicReference<TimeMark?>()
    private val historyOutboxProcessingLagSeconds = AtomicReference(0.0)
    private val historyOutboxEventTimeLagSeconds = AtomicReference(0.0)

    init {
        val activeSubscribersGauge =
            Gauge
                .builder(
                    "mozgobolt.vehicle_tracking.live_map.subscribers.active",
                    activeLiveMapSubscribers,
                    ToDoubleFunction { subscribers -> subscribers.get().toDouble() },
                )
        activeSubscribersGauge.description("Active in-memory live-map subscriptions on this instance")
        activeSubscribersGauge.register(registry)

        val writerFlushAgeGauge =
            Gauge
                .builder(
                    "mozgobolt.vehicle_tracking.telemetry.history.writer.last_flush_age_seconds",
                    lastWriterFlushAt,
                    ToDoubleFunction { lastWriterFlush ->
                        lastWriterFlush.get()?.run {
                            elapsedNow()
                                .inWholeNanoseconds
                                .coerceAtLeast(0L)
                                .toDouble()
                                .div(NANOS_PER_SECOND)
                        } ?: -1.0
                    },
                )
        writerFlushAgeGauge.description(
            "Age of the last completed telemetry history outbox batch; -1 means none has completed",
        )
        writerFlushAgeGauge.register(registry)

        val processingLagGauge =
            Gauge
                .builder(
                    "mozgobolt.vehicle_tracking.history.outbox.processing.lag.seconds",
                    historyOutboxProcessingLagSeconds,
                    ToDoubleFunction(AtomicReference<Double>::get),
                )
        processingLagGauge.description("Age in seconds of the oldest pending history outbox row by created_at")
        processingLagGauge.register(registry)

        val eventTimeLagGauge =
            Gauge
                .builder(
                    "mozgobolt.vehicle_tracking.history.outbox.event.time.lag.seconds",
                    historyOutboxEventTimeLagSeconds,
                    ToDoubleFunction(AtomicReference<Double>::get),
                )
        eventTimeLagGauge.description("Age in seconds of the oldest pending history outbox row by recorded_at")
        eventTimeLagGauge.register(registry)
    }

    override fun recordTelemetryPreparation(elapsedNanos: Long) {
        recordDuration(telemetryPreparation, elapsedNanos)
    }

    override fun recordTelemetryPostCommit(elapsedNanos: Long) {
        recordDuration(telemetryPostCommit, elapsedNanos)
    }

    override fun recordProximityAlertEvaluation(elapsedNanos: Long) {
        recordDuration(proximityAlertEvaluation, elapsedNanos)
    }

    override fun recordProximityCandidateLookup(elapsedNanos: Long) {
        recordDuration(proximityCandidateLookup, elapsedNanos)
    }

    override fun recordProximityCandidatePartition(elapsedNanos: Long) {
        recordDuration(proximityCandidatePartition, elapsedNanos)
    }

    override fun recordProximityStateChunk(elapsedNanos: Long) {
        recordDuration(proximityStateChunk, elapsedNanos)
    }

    override fun recordProximityNotificationDispatch(elapsedNanos: Long) {
        recordDuration(proximityNotificationDispatch, elapsedNanos)
    }

    override fun recordHistoryPointsStaged(stagedPoints: Int) {
        require(stagedPoints > 0) { "stagedPoints must be positive" }
        stagedHistoryPoints.increment(stagedPoints.toDouble())
    }

    override fun recordHistoryPointsSkipped(skippedPoints: Int) {
        require(skippedPoints > 0) { "skippedPoints must be positive" }
        skippedHistoryPoints.increment(skippedPoints.toDouble())
    }

    override fun recordHistoryOutboxPointsFailed(failedPoints: Int) {
        require(failedPoints > 0) { "failedPoints must be positive" }
        failedHistoryOutboxPoints.increment(failedPoints.toDouble())
    }

    override fun recordHistoryBatchRetry() {
        historyBatchRetries.increment()
    }

    override fun recordHistoryBatchFlush(
        persistedPoints: Int,
        elapsedNanos: Long,
    ) {
        require(persistedPoints >= 0) { "persistedPoints must not be negative" }
        recordDuration(historyBatchFlush, elapsedNanos)
        if (persistedPoints > 0) {
            persistedHistoryPoints.increment(persistedPoints.toDouble())
            persistedPointsPerHistoryFlush.record(persistedPoints.toDouble())
        }
        lastWriterFlushAt.set(TimeSource.Monotonic.markNow())
    }

    override fun updateHistoryOutboxLag(
        processingLagSeconds: Double,
        eventTimeLagSeconds: Double,
    ) {
        require(processingLagSeconds >= 0.0) { "processingLagSeconds must not be negative" }
        require(eventTimeLagSeconds >= 0.0) { "eventTimeLagSeconds must not be negative" }
        historyOutboxProcessingLagSeconds.set(processingLagSeconds)
        historyOutboxEventTimeLagSeconds.set(eventTimeLagSeconds)
    }

    override fun recordLiveMapPublication(
        updateCount: Int,
        acceptedUpdateCount: Int,
        subscriberCandidates: Int,
        elapsedNanos: Long,
    ) {
        require(updateCount > 0) { "updateCount must be positive" }
        require(acceptedUpdateCount in 0..updateCount) {
            "acceptedUpdateCount must be within the submitted update count"
        }
        require(subscriberCandidates >= 0) { "subscriberCandidates must not be negative" }
        recordDuration(liveMapPublish, elapsedNanos)
        submittedLiveMapUpdates.increment(updateCount.toDouble())
        if (acceptedUpdateCount > 0) acceptedLiveMapUpdates.increment(acceptedUpdateCount.toDouble())
        if (subscriberCandidates > 0) liveMapSubscriberCandidates.increment(subscriberCandidates.toDouble())
    }

    override fun recordRelayPublishDropped() {
        droppedRelayPublications.increment()
    }

    override fun recordProximityAlertDropped() {
        droppedProximityAlerts.increment()
    }

    override fun liveMapSubscriberOpened() {
        activeLiveMapSubscribers.incrementAndGet()
    }

    override fun liveMapSubscriberClosed() {
        val remaining = activeLiveMapSubscribers.decrementAndGet()
        check(remaining >= 0) { "Live-map subscriber count cannot be negative" }
    }

    private fun recordDuration(
        timer: Timer,
        elapsedNanos: Long,
    ) {
        require(elapsedNanos >= 0) { "elapsedNanos must not be negative" }
        timer.record(elapsedNanos, TimeUnit.NANOSECONDS)
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
