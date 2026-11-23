/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.feature.vehicleTracking.domain.NoOpVehicleTrackingMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MicrometerVehicleTrackingMetricsTest {
    @Test
    fun `telemetry counters timers gauges and writer age reflect local work`() {
        val registry = SimpleMeterRegistry()
        val metrics = MicrometerVehicleTrackingMetrics(registry)
        val writerAge =
            registry
                .get("mozgobolt.vehicle_tracking.telemetry.history.writer.last_flush_age_seconds")
                .gauge()
        assertEquals(-1.0, writerAge.value())

        metrics.recordTelemetryPreparation(elapsedNanos = 250_000_000)
        metrics.recordTelemetryPostCommit(elapsedNanos = 180_000_000)
        metrics.recordProximityAlertEvaluation(elapsedNanos = 120_000_000)
        metrics.recordProximityCandidateLookup(elapsedNanos = 40_000_000)
        metrics.recordProximityCandidatePartition(elapsedNanos = 30_000_000)
        metrics.recordProximityStateChunk(elapsedNanos = 80_000_000)
        metrics.recordProximityNotificationDispatch(elapsedNanos = 10_000_000)
        metrics.recordHistoryPointsStaged(stagedPoints = 10)
        metrics.recordHistoryPointsSkipped(skippedPoints = 2)
        metrics.recordHistoryOutboxPointsFailed(failedPoints = 1)
        metrics.recordHistoryBatchRetry()
        metrics.recordHistoryBatchFlush(persistedPoints = 5, elapsedNanos = 250_000_000)
        metrics.recordLiveMapPublication(
            updateCount = 100,
            acceptedUpdateCount = 90,
            subscriberCandidates = 240,
            elapsedNanos = 120_000_000,
        )
        metrics.recordRelayPublishDropped()
        metrics.liveMapSubscriberOpened()
        metrics.liveMapSubscriberOpened()
        metrics.liveMapSubscriberClosed()

        assertEquals(
            10.0,
            registry.get("mozgobolt.vehicle_tracking.telemetry.history.outbox.points.staged").counter().count(),
        )
        assertEquals(
            2.0,
            registry.get("mozgobolt.vehicle_tracking.telemetry.history.points.skipped").counter().count(),
        )
        assertEquals(
            1.0,
            registry.get("mozgobolt.vehicle_tracking.telemetry.history.outbox.points.failed").counter().count(),
        )
        assertEquals(
            1.0,
            registry.get("mozgobolt.vehicle_tracking.telemetry.history.batch.retries").counter().count(),
        )
        assertEquals(
            5.0,
            registry.get("mozgobolt.vehicle_tracking.telemetry.history.points.persisted").counter().count(),
        )
        assertEquals(
            1,
            registry.get("mozgobolt.vehicle_tracking.telemetry.history.batch.flush.points").summary().count(),
        )
        assertEquals(
            5.0,
            registry.get("mozgobolt.vehicle_tracking.telemetry.history.batch.flush.points").summary().totalAmount(),
        )
        assertEquals(
            1,
            registry.get("mozgobolt.vehicle_tracking.telemetry.preparation").timer().count(),
        )
        assertEquals(
            250.0,
            registry.get("mozgobolt.vehicle_tracking.telemetry.preparation").timer().totalTime(TimeUnit.MILLISECONDS),
        )
        assertEquals(
            1,
            registry.get("mozgobolt.vehicle_tracking.telemetry.post_commit").timer().count(),
        )
        assertEquals(
            1,
            registry.get("mozgobolt.vehicle_tracking.telemetry.proximity_alert.evaluation").timer().count(),
        )
        assertEquals(
            1,
            registry.get("mozgobolt.vehicle_tracking.telemetry.proximity_alert.candidate_lookup").timer().count(),
        )
        assertEquals(
            40.0,
            registry
                .get("mozgobolt.vehicle_tracking.telemetry.proximity_alert.candidate_lookup")
                .timer()
                .totalTime(TimeUnit.MILLISECONDS),
        )
        assertEquals(
            1,
            registry.get("mozgobolt.vehicle_tracking.telemetry.proximity_alert.candidate_partition").timer().count(),
        )
        assertEquals(
            1,
            registry.get("mozgobolt.vehicle_tracking.telemetry.proximity_alert.state_chunk").timer().count(),
        )
        assertEquals(
            1,
            registry
                .get("mozgobolt.vehicle_tracking.telemetry.proximity_alert.notification_dispatch")
                .timer()
                .count(),
        )
        assertEquals(
            1,
            registry.get("mozgobolt.vehicle_tracking.telemetry.history.batch.flush").timer().count(),
        )
        assertEquals(
            100.0,
            registry.get("mozgobolt.vehicle_tracking.live_map.updates.submitted").counter().count(),
        )
        assertEquals(
            90.0,
            registry.get("mozgobolt.vehicle_tracking.live_map.updates.accepted").counter().count(),
        )
        assertEquals(
            240.0,
            registry.get("mozgobolt.vehicle_tracking.live_map.subscriber.candidates").counter().count(),
        )
        assertEquals(
            1,
            registry.get("mozgobolt.vehicle_tracking.live_map.publish").timer().count(),
        )
        assertEquals(
            1.0,
            registry.get("mozgobolt.vehicle_tracking.live_map.relay.publish.dropped").counter().count(),
        )
        metrics.recordHistoryBatchFlush(persistedPoints = 0, elapsedNanos = 0)
        metrics.updateHistoryOutboxLag(processingLagSeconds = 3.5, eventTimeLagSeconds = 12.25)
        assertEquals(
            2,
            registry.get("mozgobolt.vehicle_tracking.telemetry.history.batch.flush").timer().count(),
        )
        assertEquals(
            1,
            registry.get("mozgobolt.vehicle_tracking.telemetry.history.batch.flush.points").summary().count(),
        )
        assertEquals(
            1.0,
            registry.get("mozgobolt.vehicle_tracking.live_map.subscribers.active").gauge().value(),
        )
        assertEquals(
            3.5,
            registry.get("mozgobolt.vehicle_tracking.history.outbox.processing.lag.seconds").gauge().value(),
        )
        assertEquals(
            12.25,
            registry.get("mozgobolt.vehicle_tracking.history.outbox.event.time.lag.seconds").gauge().value(),
        )
        assertTrue(writerAge.value() >= 0.0)
    }

    @Test
    fun `invalid operational metric inputs fail fast`() {
        val registry = SimpleMeterRegistry()
        val metrics = MicrometerVehicleTrackingMetrics(registry)

        assertFailsWith<IllegalArgumentException> { metrics.recordHistoryPointsStaged(stagedPoints = 0) }
        assertFailsWith<IllegalArgumentException> { metrics.recordHistoryPointsSkipped(skippedPoints = 0) }
        assertFailsWith<IllegalArgumentException> { metrics.recordHistoryOutboxPointsFailed(failedPoints = 0) }
        assertFailsWith<IllegalArgumentException> {
            metrics.recordHistoryBatchFlush(persistedPoints = -1, elapsedNanos = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            metrics.recordHistoryBatchFlush(persistedPoints = 1, elapsedNanos = -1)
        }
        assertFailsWith<IllegalArgumentException> { metrics.recordTelemetryPreparation(elapsedNanos = -1) }
        assertFailsWith<IllegalArgumentException> { metrics.recordTelemetryPostCommit(elapsedNanos = -1) }
        assertFailsWith<IllegalArgumentException> { metrics.recordProximityAlertEvaluation(elapsedNanos = -1) }
        assertFailsWith<IllegalArgumentException> { metrics.recordProximityCandidateLookup(elapsedNanos = -1) }
        assertFailsWith<IllegalArgumentException> { metrics.recordProximityCandidatePartition(elapsedNanos = -1) }
        assertFailsWith<IllegalArgumentException> { metrics.recordProximityStateChunk(elapsedNanos = -1) }
        assertFailsWith<IllegalArgumentException> { metrics.recordProximityNotificationDispatch(elapsedNanos = -1) }
        assertFailsWith<IllegalArgumentException> {
            metrics.recordLiveMapPublication(
                updateCount = 0,
                acceptedUpdateCount = 0,
                subscriberCandidates = 0,
                elapsedNanos = 0,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            metrics.recordLiveMapPublication(
                updateCount = 1,
                acceptedUpdateCount = 2,
                subscriberCandidates = 0,
                elapsedNanos = 0,
            )
        }
        assertFailsWith<IllegalArgumentException> {
            metrics.recordLiveMapPublication(
                updateCount = 1,
                acceptedUpdateCount = 0,
                subscriberCandidates = 0,
                elapsedNanos = -1,
            )
        }
        assertEquals(
            0.0,
            registry.get("mozgobolt.vehicle_tracking.telemetry.history.points.persisted").counter().count(),
        )
        assertEquals(
            0.0,
            registry.get("mozgobolt.vehicle_tracking.live_map.updates.submitted").counter().count(),
        )
        assertFailsWith<IllegalStateException> { metrics.liveMapSubscriberClosed() }
    }

    @Test
    fun `live subscriber gauge stays consistent under concurrent churn`() {
        val registry = SimpleMeterRegistry()
        val metrics = MicrometerVehicleTrackingMetrics(registry)
        val workers = Executors.newFixedThreadPool(WORKER_COUNT)
        val subscribers = registry.get("mozgobolt.vehicle_tracking.live_map.subscribers.active").gauge()

        try {
            repeatConcurrently(workers) { metrics.liveMapSubscriberOpened() }
            assertEquals((WORKER_COUNT * OPERATIONS_PER_WORKER).toDouble(), subscribers.value())

            repeatConcurrently(workers) { metrics.liveMapSubscriberClosed() }
            assertEquals(0.0, subscribers.value())
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `disabled operational metrics accept events without collecting state`() {
        NoOpVehicleTrackingMetrics.recordTelemetryPreparation(elapsedNanos = 1)
        NoOpVehicleTrackingMetrics.recordTelemetryPostCommit(elapsedNanos = 1)
        NoOpVehicleTrackingMetrics.recordProximityAlertEvaluation(elapsedNanos = 1)
        NoOpVehicleTrackingMetrics.recordProximityCandidateLookup(elapsedNanos = 1)
        NoOpVehicleTrackingMetrics.recordProximityCandidatePartition(elapsedNanos = 1)
        NoOpVehicleTrackingMetrics.recordProximityStateChunk(elapsedNanos = 1)
        NoOpVehicleTrackingMetrics.recordProximityNotificationDispatch(elapsedNanos = 1)
        NoOpVehicleTrackingMetrics.recordHistoryPointsStaged(stagedPoints = 1)
        NoOpVehicleTrackingMetrics.recordHistoryPointsSkipped(skippedPoints = 1)
        NoOpVehicleTrackingMetrics.recordHistoryOutboxPointsFailed(failedPoints = 1)
        NoOpVehicleTrackingMetrics.recordHistoryBatchRetry()
        NoOpVehicleTrackingMetrics.recordHistoryBatchFlush(persistedPoints = 1, elapsedNanos = 1)
        NoOpVehicleTrackingMetrics.recordLiveMapPublication(
            updateCount = 1,
            acceptedUpdateCount = 1,
            subscriberCandidates = 1,
            elapsedNanos = 1,
        )
        NoOpVehicleTrackingMetrics.recordRelayPublishDropped()
        NoOpVehicleTrackingMetrics.liveMapSubscriberOpened()
        NoOpVehicleTrackingMetrics.liveMapSubscriberClosed()
    }

    private fun repeatConcurrently(
        workers: ExecutorService,
        operation: () -> Unit,
    ) {
        val futures =
            (0 until WORKER_COUNT).map {
                workers.submit {
                    repeat(OPERATIONS_PER_WORKER) { operation() }
                }
            }
        futures.forEach { it.get(5, TimeUnit.SECONDS) }
    }

    private companion object {
        const val WORKER_COUNT = 8
        const val OPERATIONS_PER_WORKER = 1_000
    }
}
