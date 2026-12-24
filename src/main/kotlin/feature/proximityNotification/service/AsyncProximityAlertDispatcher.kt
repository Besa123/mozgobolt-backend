/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.service

import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.proximityNotification.domain.ProximityAlertService
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertBatch
import com.mozgobolt.feature.vehicleTracking.domain.NoOpVehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.ProximityMetrics
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

private val logger = KotlinLogging.logger {}
private const val DEFAULT_QUEUE_CAPACITY = 256

/**
 * Decouples [ProximityAlertService.evaluateBatch] from telemetry HTTP requests via a bounded
 * queue drained on [backgroundScope], dropping overflow batches with [ProximityMetrics] accounting
 * instead of blocking telemetry ingestion or growing unbounded memory.
 */
class AsyncProximityAlertDispatcher(
    private val delegate: ProximityAlertService,
    private val backgroundScope: ApplicationBackgroundScope,
    private val metrics: ProximityMetrics = NoOpVehicleTrackingMetrics,
    private val queueCapacity: Int = DEFAULT_QUEUE_CAPACITY,
) : ProximityAlertService {
    init {
        require(queueCapacity > 0) { "queueCapacity must be positive" }
    }

    private val queue = Channel<ProximityAlertBatch>(capacity = queueCapacity)
    private val started = AtomicBoolean(false)

    @Volatile
    private var workerJob: Job? = null

    /** Starts the background consumer coroutine if it has not already been started. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        workerJob =
            backgroundScope.launch(CoroutineName("async-proximity-alert-dispatcher")) {
                for (batch in queue) {
                    runSuspendCatching {
                        delegate.evaluateBatch(batch)
                    }.onError { error ->
                        logger.warn(error) {
                            "Async proximity alert evaluation failed for " +
                                "vehicle=${batch.vehicleId} assignment=${batch.assignmentId}"
                        }
                    }
                }
            }
    }

    /** Stops accepting new batches and cancels the background consumer coroutine. */
    fun stop() {
        queue.close()
        workerJob?.cancel()
        workerJob = null
    }

    override suspend fun evaluateBatch(batch: ProximityAlertBatch) {
        start()
        val result = queue.trySend(batch)
        if (result.isFailure) {
            metrics.recordProximityAlertDropped()
            logger.warn {
                "Dropped proximity alert batch vehicle=${batch.vehicleId} " +
                    "assignment=${batch.assignmentId} because async queue (capacity=$queueCapacity) is full"
            }
        }
    }
}
