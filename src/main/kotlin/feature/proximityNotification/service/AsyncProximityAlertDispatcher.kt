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
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}
private const val DEFAULT_QUEUE_CAPACITY = 256
private val DEFAULT_DRAIN_TIMEOUT = 5.seconds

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
    private val lifecycleLock = Any()
    private var isStopped = false
    private var workerJob: Job? = null

    /** Starts the background consumer coroutine if it has not already been started. */
    fun start() {
        synchronized(lifecycleLock) {
            if (isStopped || workerJob != null) return
            workerJob =
                backgroundScope.launch(CoroutineName("async-proximity-alert-dispatcher")) {
                    consumeQueue()
                }
        }
    }

    private suspend fun consumeQueue() {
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

    /**
     * Closes the queue so new batches fail closed, awaits up to [timeout] for already-queued
     * batches to finish, and cancels the worker only if it does not complete in time.
     */
    @Suppress("RedundantSuspendModifier") // Detekt K1 misses suspend resolution on withTimeoutOrNull/join.
    suspend fun drainAndStop(timeout: Duration = DEFAULT_DRAIN_TIMEOUT) {
        require(!timeout.isNegative()) { "timeout must be non-negative" }
        val jobToJoin =
            synchronized(lifecycleLock) {
                isStopped = true
                queue.close()
                workerJob
            }
        if (jobToJoin != null) {
            val completed = withTimeoutOrNull(timeout.inWholeMilliseconds) { jobToJoin.join() }
            if (completed == null) {
                logger.warn {
                    "Async proximity alert dispatcher did not drain within $timeout; cancelling worker"
                }
                jobToJoin.cancel()
            }
        }
        synchronized(lifecycleLock) {
            if (workerJob === jobToJoin) {
                workerJob = null
            }
        }
    }

    /** Stops accepting new batches and cancels the background consumer coroutine. */
    fun stop() {
        val jobToCancel =
            synchronized(lifecycleLock) {
                isStopped = true
                queue.close()
                val job = workerJob
                workerJob = null
                job
            }
        jobToCancel?.cancel()
    }

    override suspend fun evaluateBatch(batch: ProximityAlertBatch) {
        start()
        val result = queue.trySend(batch)
        if (result.isFailure) {
            metrics.recordProximityAlertDropped()
            val reason = if (result.isClosed) "closed" else "full"
            logger.warn {
                "Dropped proximity alert batch vehicle=${batch.vehicleId} " +
                    "assignment=${batch.assignmentId} because async queue (capacity=$queueCapacity) is $reason"
            }
        }
    }
}
