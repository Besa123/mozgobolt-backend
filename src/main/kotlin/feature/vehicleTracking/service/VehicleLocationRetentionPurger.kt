/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.database.DEFAULT_MAX_PURGE_BATCHES_PER_TICK
import com.mozgobolt.core.database.DEFAULT_PURGE_BATCH_SIZE
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.drainChunkedBatchesAcrossTransactions
import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.vehicleTracking.domain.NoOpVehicleLocationPartitionManager
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationPartitionManager
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationRepository
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}
private val DEFAULT_PURGE_CHECK_INTERVAL = 24.hours
private val DEFAULT_ERASURE_CHECK_INTERVAL = 1.minutes

// A completed driving session's location history is kept only long enough to be useful for
// payroll/hours verification — the user's own stated reason for retaining it at all — not as
// permanent analytics. The 30-day clock starts when a session ends, not when each point was
// recorded. A separate stale-session reaper ends assignments after 12 hours without accepted
// telemetry so an abandoned assignment cannot retain history indefinitely.
internal val LOCATION_RETENTION_PERIOD = 30.days
internal val PARTITION_RETENTION_PERIOD = 35.days

/**
 * Purges expired points from both the history table and its durable staging outbox, drains the
 * asynchronous `user_location_erasure_queue` in bounded chunks, and maintains weekly
 * `vehicle_locations` partitions (pre-creating upcoming partitions and detaching/dropping expired ones).
 */
class VehicleLocationRetentionPurger(
    private val repository: VehicleLocationRepository,
    private val outbox: VehicleLocationHistoryOutboxRepository,
    private val tx: TransactionalRunner,
    private val backgroundScope: ApplicationBackgroundScope,
    private val checkInterval: Duration = DEFAULT_PURGE_CHECK_INTERVAL,
    private val retentionPeriod: Duration = LOCATION_RETENTION_PERIOD,
    private val partitionManager: VehicleLocationPartitionManager = NoOpVehicleLocationPartitionManager,
    private val partitionRetentionPeriod: Duration = PARTITION_RETENTION_PERIOD,
    private val erasureCheckInterval: Duration = DEFAULT_ERASURE_CHECK_INTERVAL,
    private val batchSize: Int = DEFAULT_PURGE_BATCH_SIZE,
    private val maxBatchesPerRun: Int = DEFAULT_MAX_PURGE_BATCHES_PER_TICK,
) {
    init {
        require(checkInterval.isFinite() && checkInterval > Duration.ZERO) {
            "Vehicle location purge interval must be finite and positive"
        }
        require(retentionPeriod.isFinite() && retentionPeriod > Duration.ZERO) {
            "Vehicle location retention period must be finite and positive"
        }
        require(partitionRetentionPeriod.isFinite() && partitionRetentionPeriod > Duration.ZERO) {
            "Vehicle location partition retention period must be finite and positive"
        }
        require(erasureCheckInterval.isFinite() && erasureCheckInterval > Duration.ZERO) {
            "Vehicle location erasure sweep interval must be finite and positive"
        }
        require(batchSize > 0) { "Vehicle location purge batch size must be positive" }
        require(maxBatchesPerRun > 0) { "Vehicle location purge max batches per run must be positive" }
    }

    private var job: Job? = null
    private var erasureJob: Job? = null

    @Synchronized
    fun start() {
        if (job?.isActive != true) {
            job = launchRetentionJob()
        }
        if (erasureJob?.isActive != true) {
            erasureJob = launchErasureJob()
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        erasureJob?.cancel()
        erasureJob = null
    }

    suspend fun ensurePartitions(): Int = partitionManager.ensurePartitions()

    suspend fun purge(): Int {
        val initial =
            tx.transactional {
                setSystemRlsScopeInCurrentTransaction()
                val now = outbox.currentDatabaseTime()
                val cutoff = now.minus(retentionPeriod.toJavaDuration())
                InitialPurgeBatch(
                    databaseNow = now,
                    deletedLocations = repository.purgeOlderThanBatch(cutoff = cutoff, limit = batchSize),
                    deletedOutbox = outbox.purgeOlderThanBatch(cutoff = cutoff, limit = batchSize),
                    firstErasureBatch = repository.eraseNextQueuedUserLocationsBatch(batchSize),
                )
            }
        val cutoff = initial.databaseNow.minus(retentionPeriod.toJavaDuration())
        val totalLocations = drainLocationBatches(cutoff, initial.deletedLocations)
        val totalOutbox = drainOutboxBatches(cutoff, initial.deletedOutbox)
        if (initial.firstErasureBatch != null) {
            drainRemainingUserErasureBatches()
        }
        val partitionCutoff = initial.databaseNow.minus(partitionRetentionPeriod.toJavaDuration())
        partitionManager.dropExpiredPartitions(partitionCutoff)
        return totalLocations + totalOutbox
    }

    /** Drains queued deleted-user location erasures in bounded `LIMIT 1000` transactions. */
    suspend fun drainUserErasureQueue(): Int {
        var totalDeleted = 0
        var batches = 0
        while (batches < maxBatchesPerRun) {
            val batchDeleted =
                tx.transactional {
                    setSystemRlsScopeInCurrentTransaction()
                    repository.eraseNextQueuedUserLocationsBatch(batchSize)
                } ?: break
            totalDeleted += batchDeleted
            batches++
        }
        return totalDeleted
    }

    private fun launchRetentionJob(): Job =
        backgroundScope.launch(CoroutineName("vehicle-location-retention-purger")) {
            ensurePartitionsSafely()
            while (isActive) {
                delay(checkInterval)
                ensurePartitionsSafely()
                // A single failed purge must not kill the periodic loop.
                runSuspendCatching { purge() }
                    .onError { failure ->
                        logger.error(failure) { "Failed to purge stale vehicle locations; retrying next interval" }
                    }
            }
        }

    private fun launchErasureJob(): Job =
        backgroundScope.launch(CoroutineName("user-location-erasure-sweeper")) {
            while (isActive) {
                delay(erasureCheckInterval)
                runSuspendCatching { drainUserErasureQueue() }
                    .onError { failure ->
                        logger.error(failure) { "Failed to drain user_location_erasure_queue; retrying next interval" }
                    }
            }
        }

    private suspend fun drainLocationBatches(
        cutoff: Instant,
        firstBatchCount: Int,
    ): Int =
        drainChunkedBatchesAcrossTransactions(
            batchLimit = batchSize,
            maxBatches = maxBatchesPerRun,
            firstBatchCount = firstBatchCount,
        ) {
            tx.transactional {
                setSystemRlsScopeInCurrentTransaction()
                repository.purgeOlderThanBatch(cutoff = cutoff, limit = batchSize)
            }
        }

    private suspend fun drainOutboxBatches(
        cutoff: Instant,
        firstBatchCount: Int,
    ): Int =
        drainChunkedBatchesAcrossTransactions(
            batchLimit = batchSize,
            maxBatches = maxBatchesPerRun,
            firstBatchCount = firstBatchCount,
        ) {
            tx.transactional {
                setSystemRlsScopeInCurrentTransaction()
                outbox.purgeOlderThanBatch(cutoff = cutoff, limit = batchSize)
            }
        }

    private suspend fun drainRemainingUserErasureBatches() {
        var batches = 1
        while (batches < maxBatchesPerRun) {
            tx.transactional {
                setSystemRlsScopeInCurrentTransaction()
                repository.eraseNextQueuedUserLocationsBatch(batchSize)
            } ?: break
            batches++
        }
    }

    private suspend fun ensurePartitionsSafely() {
        runSuspendCatching { ensurePartitions() }
            .onError { failure ->
                logger.error(failure) {
                    "Failed to ensure vehicle_locations partitions; retrying next interval"
                }
            }
    }

    private data class InitialPurgeBatch(
        val databaseNow: Instant,
        val deletedLocations: Int,
        val deletedOutbox: Int,
        val firstErasureBatch: Int?,
    )
}
