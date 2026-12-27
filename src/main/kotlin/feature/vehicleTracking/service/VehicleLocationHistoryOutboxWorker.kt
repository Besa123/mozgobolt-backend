/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.database.TransactionSavepointFailure
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.core.observability.CorrelationId
import com.mozgobolt.core.observability.withCorrelationIdMdc
import com.mozgobolt.core.resilience.outboxRetryDelayMillis
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.vehicleTracking.domain.NoOpVehicleLocationPartitionManager
import com.mozgobolt.feature.vehicleTracking.domain.NoOpVehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.PendingOutboxTimestamps
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxPoint
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationPartitionManager
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingMetrics
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import java.sql.SQLException
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import java.time.Duration as JavaDuration

private val logger = KotlinLogging.logger {}
private val DEFAULT_POLL_INTERVAL = 250.milliseconds
private val DEFAULT_LAG_SAMPLE_INTERVAL = 15.seconds
private const val DEFAULT_BATCH_SIZE = 1_000
internal const val MAX_HISTORY_OUTBOX_ATTEMPTS = 8
internal const val MAX_SAVEPOINTS_PER_TRANSACTION = 16
internal const val HISTORY_OUTBOX_MICRO_BATCH_SIZE = 8
private const val MAX_FAILURE_TYPE_LENGTH = 100
private const val PG_CHECK_VIOLATION_SQL_STATE = "23514"
private const val MISSING_PARTITION_ERROR_FRAGMENT = "no partition of relation"
private const val MILLIS_PER_SECOND = 1_000.0

/**
 * Copies durable staged telemetry into `vehicle_locations`. Each claimed batch and its history
 * writes share one PostgreSQL transaction; a process crash releases its row locks and leaves the
 * outbox points available for another app instance.
 *
 * Savepoints per transaction are capped at [MAX_SAVEPOINTS_PER_TRANSACTION] (well below PostgreSQL's
 * 64 cached subtransaction IDs); poisoned batches exceeding the budget fall back to independent
 * micro-transactions of at most [HISTORY_OUTBOX_MICRO_BATCH_SIZE] rows.
 */
class VehicleLocationHistoryOutboxWorker(
    private val outbox: VehicleLocationHistoryOutboxRepository,
    private val repository: VehicleLocationRepository,
    private val tx: TransactionalRunner,
    private val backgroundScope: ApplicationBackgroundScope,
    private val pollInterval: Duration = DEFAULT_POLL_INTERVAL,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val metrics: VehicleTrackingMetrics = NoOpVehicleTrackingMetrics,
    private val partitionManager: VehicleLocationPartitionManager = NoOpVehicleLocationPartitionManager,
    private val lagSampleInterval: Duration = DEFAULT_LAG_SAMPLE_INTERVAL,
    private val retryDelayMillis: (Int) -> Long = { attempt -> outboxRetryDelayMillis(attempt) },
) {
    private var job: Job? = null
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private var lastLagSampleAt: TimeSource.Monotonic.ValueTimeMark? = null

    init {
        require(pollInterval.isFinite() && pollInterval > Duration.ZERO) {
            "History outbox poll interval must be finite and positive"
        }
        require(batchSize > 0) { "History outbox batch size must be positive" }
        require(lagSampleInterval.isFinite() && !lagSampleInterval.isNegative()) {
            "History outbox lag sample interval must be finite and non-negative"
        }
    }

    @Synchronized
    fun start() {
        if (job?.isActive == true) return

        job =
            backgroundScope.launch(CoroutineName("vehicle-location-history-outbox-worker")) {
                while (isActive) {
                    runPollIteration()
                }
            }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    fun wake() {
        wakeups.trySend(Unit)
    }

    internal suspend fun processBatchOnce(): Int? {
        val startedAt = TimeSource.Monotonic.markNow()
        val claimedBatch =
            tx.transactional {
                setSystemRlsScopeInCurrentTransaction()
                val now = outbox.currentDatabaseTime()
                val claimed = outbox.claimBatch(now = now, limit = batchSize)
                if (claimed.points.isEmpty() && claimed.quarantinedCount == 0) {
                    null
                } else {
                    val summary =
                        if (claimed.points.isEmpty()) {
                            FlushSummary()
                        } else {
                            persistClaimedPoints(claimed.points, now, SavepointBudget())
                        }
                    ClaimedBatch(
                        pointCount = claimed.points.size,
                        quarantinedCount = claimed.quarantinedCount,
                        summary = summary,
                    )
                }
            }
        sampleOutboxLagIfDue()
        if (claimedBatch == null) return null

        val resolvedSummary = resolveDeferredPoints(claimedBatch.summary)
        val combinedSummary =
            resolvedSummary.copy(
                failedPoints = resolvedSummary.failedPoints + claimedBatch.quarantinedCount,
            )
        val result =
            FlushResult(
                claimedPoints = claimedBatch.pointCount,
                summary = combinedSummary,
                elapsedNanos = startedAt.elapsedNow().inWholeNanoseconds,
            )
        ensureMissingPartitionsOutsideTransaction(combinedSummary.missingPartitionAnchors)
        recordResult(result)
        return result.claimedPoints
    }

    private suspend fun runPollIteration() {
        runSuspendCatching { processBatchOnce() }
            .foldSuspend(
                onSuccess = { claimedPoints ->
                    if (claimedPoints == null) {
                        withTimeoutOrNull(pollInterval) { wakeups.receive() }
                    }
                },
                onError = { failure ->
                    logger.warn {
                        "Vehicle location history outbox poll failed (${failure.javaClass.simpleName}); retrying"
                    }
                    withTimeoutOrNull(pollInterval) { wakeups.receive() }
                },
            )
    }

    private suspend fun resolveDeferredPoints(summary: FlushSummary): FlushSummary {
        if (summary.deferredPointIds.isEmpty()) return summary
        var combined = summary.copy(deferredPointIds = emptyList())
        summary.deferredPointIds.chunked(HISTORY_OUTBOX_MICRO_BATCH_SIZE).forEach { chunkIds ->
            val microSummary =
                tx.transactional {
                    setSystemRlsScopeInCurrentTransaction()
                    val now = outbox.currentDatabaseTime()
                    val reClaimed = outbox.claimByIds(chunkIds, now)
                    if (reClaimed.isEmpty()) {
                        FlushSummary()
                    } else {
                        persistClaimedPoints(reClaimed, now, SavepointBudget())
                    }
                }
            check(microSummary.deferredPointIds.isEmpty()) {
                "Micro-batch exceeded savepoint budget; deferred points remained"
            }
            combined += microSummary
        }
        return combined
    }

    private suspend fun persistClaimedPoints(
        points: List<VehicleLocationHistoryOutboxPoint>,
        databaseNow: Instant,
        budget: SavepointBudget,
    ): FlushSummary {
        if (!budget.tryConsume()) {
            return FlushSummary(deferredPointIds = points.map(VehicleLocationHistoryOutboxPoint::id))
        }
        val result =
            runSuspendCatching {
                tx.savepoint {
                    repository.insertAllForCurrentReferences(points.map(VehicleLocationHistoryOutboxPoint::update))
                }
            }

        return result.foldSuspend(
            onSuccess = { skippedPoints ->
                val deleted = outbox.deleteProcessed(points.map(VehicleLocationHistoryOutboxPoint::id))
                check(deleted == points.size) { "Claimed history outbox points changed before completion" }
                FlushSummary(persistedPoints = points.size - skippedPoints, skippedPoints = skippedPoints)
            },
            onError = { failure ->
                handleInsertFailure(points, databaseNow, budget, failure)
            },
        )
    }

    private suspend fun handleInsertFailure(
        points: List<VehicleLocationHistoryOutboxPoint>,
        databaseNow: Instant,
        budget: SavepointBudget,
        failure: Throwable,
    ): FlushSummary {
        if (failure is TransactionSavepointFailure) throw failure
        if (failure !is SQLException && failure !is ExposedSQLException) throw failure

        val failureType = failure.javaClass.simpleName.take(MAX_FAILURE_TYPE_LENGTH)
        return when {
            failure.isPermanentRowFailure() && points.size > 1 -> {
                if (budget.remaining <= 0) {
                    FlushSummary(deferredPointIds = points.map(VehicleLocationHistoryOutboxPoint::id))
                } else {
                    val midpoint = points.size / 2
                    persistClaimedPoints(points.subList(0, midpoint), databaseNow, budget) +
                        persistClaimedPoints(points.subList(midpoint, points.size), databaseNow, budget)
                }
            }

            failure.isPermanentRowFailure() -> {
                markSinglePointFailed(points.single(), databaseNow, failureType)
            }

            else -> {
                scheduleBatchRetry(points, databaseNow, failure, failureType)
            }
        }
    }

    private suspend fun scheduleBatchRetry(
        points: List<VehicleLocationHistoryOutboxPoint>,
        databaseNow: Instant,
        failure: Throwable,
        failureType: String,
    ): FlushSummary {
        val (exhaustedPoints, retryablePoints) =
            points.partition { it.attemptCount + 1 >= MAX_HISTORY_OUTBOX_ATTEMPTS }
        exhaustedPoints.forEach { point ->
            markSinglePointFailed(point, databaseNow, failureType)
        }
        if (retryablePoints.isEmpty()) {
            return FlushSummary(failedPoints = exhaustedPoints.size)
        }
        val maxAttemptCount = retryablePoints.maxOf(VehicleLocationHistoryOutboxPoint::attemptCount)
        // This outbox increments attempt_count in scheduleRetry, so the first retry
        // sees a stored count of 0. Normalize to the helper's 1-based attempt input.
        val nextAttemptAt = databaseNow.plusMillis(retryDelayMillis(maxAttemptCount + 1))
        val scheduled =
            outbox.scheduleRetry(
                ids = retryablePoints.map(VehicleLocationHistoryOutboxPoint::id),
                nextAttemptAt = nextAttemptAt,
                failureType = failureType,
            )
        check(scheduled == retryablePoints.size) { "Claimed history outbox points changed before retry scheduling" }
        val missingAnchors =
            if (failure.isMissingPartitionFailure()) {
                retryablePoints.map { point -> utcIsoWeekStart(point.update.receivedAt) }.toSet()
            } else {
                emptySet()
            }
        return FlushSummary(
            retryingPoints = retryablePoints.size,
            failedPoints = exhaustedPoints.size,
            missingPartitionAnchors = missingAnchors,
        )
    }

    private suspend fun markSinglePointFailed(
        failedPoint: VehicleLocationHistoryOutboxPoint,
        databaseNow: Instant,
        failureType: String,
    ): FlushSummary {
        withCorrelationIdMdc(CorrelationId.parseOrNull(failedPoint.correlationId)) {
            check(outbox.markFailed(failedPoint.id, databaseNow, failureType)) {
                "Claimed history outbox point changed before it was marked failed"
            }
            logger.warn {
                "Marked vehicle_location_history_outbox id=${failedPoint.id} permanently failed " +
                    "(failureType=$failureType)"
            }
        }
        return FlushSummary(failedPoints = 1)
    }

    private fun recordResult(result: FlushResult) {
        metrics.recordHistoryBatchFlush(
            persistedPoints = result.summary.persistedPoints,
            elapsedNanos = result.elapsedNanos,
        )
        if (result.summary.retryingPoints > 0) metrics.recordHistoryBatchRetry()
        if (result.summary.skippedPoints > 0) {
            metrics.recordHistoryPointsSkipped(result.summary.skippedPoints)
            logger.warn { "Skipped ${result.summary.skippedPoints} stale vehicle-location history point(s)" }
        }
        if (result.summary.failedPoints > 0) {
            metrics.recordHistoryOutboxPointsFailed(result.summary.failedPoints)
            logger.error { "Permanently failed to persist ${result.summary.failedPoints} vehicle-location point(s)" }
        }
    }

    private suspend fun ensureMissingPartitionsOutsideTransaction(anchors: Set<Instant>) {
        if (anchors.isEmpty()) return
        anchors.forEach { anchor ->
            runSuspendCatching { partitionManager.ensurePartitions(anchor = anchor) }
                .onError { failure ->
                    logger.warn(failure) {
                        "Failed to provision missing vehicle_locations partition for anchor $anchor"
                    }
                }
        }
    }

    private suspend fun sampleOutboxLagIfDue() {
        val lastSample = lastLagSampleAt
        if (lastSample != null && lastSample.elapsedNow() < lagSampleInterval) return
        val (now, oldest) =
            tx.transactional {
                outbox.currentDatabaseTime() to outbox.findOldestPendingTimestamps()
            }
        lastLagSampleAt = TimeSource.Monotonic.markNow()
        recordOutboxLag(metrics, now, oldest)
    }
}

private class SavepointBudget(
    initialRemaining: Int = MAX_SAVEPOINTS_PER_TRANSACTION,
) {
    var remaining: Int = initialRemaining
        private set

    fun tryConsume(): Boolean {
        if (remaining <= 0) return false
        remaining--
        return true
    }
}

private data class FlushSummary(
    val persistedPoints: Int = 0,
    val skippedPoints: Int = 0,
    val retryingPoints: Int = 0,
    val failedPoints: Int = 0,
    val missingPartitionAnchors: Set<Instant> = emptySet(),
    val deferredPointIds: List<Long> = emptyList(),
)

private data class FlushResult(
    val claimedPoints: Int,
    val summary: FlushSummary,
    val elapsedNanos: Long,
)

private data class ClaimedBatch(
    val pointCount: Int,
    val quarantinedCount: Int = 0,
    val summary: FlushSummary,
)

private operator fun FlushSummary.plus(other: FlushSummary): FlushSummary =
    FlushSummary(
        persistedPoints = persistedPoints + other.persistedPoints,
        skippedPoints = skippedPoints + other.skippedPoints,
        retryingPoints = retryingPoints + other.retryingPoints,
        failedPoints = failedPoints + other.failedPoints,
        missingPartitionAnchors = missingPartitionAnchors + other.missingPartitionAnchors,
        deferredPointIds = deferredPointIds + other.deferredPointIds,
    )

private fun recordOutboxLag(
    metrics: VehicleTrackingMetrics,
    now: Instant,
    oldest: PendingOutboxTimestamps?,
) {
    if (oldest == null) {
        metrics.updateHistoryOutboxLag(
            processingLagSeconds = 0.0,
            eventTimeLagSeconds = 0.0,
        )
        return
    }
    val processingLagSeconds =
        JavaDuration.between(oldest.oldestCreatedAt, now).toMillis().coerceAtLeast(0L) / MILLIS_PER_SECOND
    val eventTimeLagSeconds =
        JavaDuration.between(oldest.oldestRecordedAt, now).toMillis().coerceAtLeast(0L) / MILLIS_PER_SECOND
    metrics.updateHistoryOutboxLag(
        processingLagSeconds = processingLagSeconds,
        eventTimeLagSeconds = eventTimeLagSeconds,
    )
}

private fun utcIsoWeekStart(instant: Instant): Instant =
    instant
        .atZone(ZoneOffset.UTC)
        .toLocalDate()
        .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        .atStartOfDay(ZoneOffset.UTC)
        .toInstant()

private fun Throwable.isMissingPartitionFailure(): Boolean =
    generateSequence(this) { it.cause }
        .filterIsInstance<SQLException>()
        .any { sqlException ->
            sqlException.sqlState == PG_CHECK_VIOLATION_SQL_STATE &&
                sqlException.message?.contains(MISSING_PARTITION_ERROR_FRAGMENT, ignoreCase = true) == true
        }

private fun Throwable.isPermanentRowFailure(): Boolean =
    !isMissingPartitionFailure() &&
        generateSequence(this) { it.cause }
            .filterIsInstance<SQLException>()
            .any { sqlException ->
                sqlException.sqlState?.startsWith("22") == true || sqlException.sqlState?.startsWith("23") == true
            }
