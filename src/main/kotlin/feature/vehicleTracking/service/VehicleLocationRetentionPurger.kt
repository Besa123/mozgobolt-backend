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
import com.mozgobolt.feature.compliance.domain.ActiveLegalHoldState
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.NoOpLegalHoldChecker
import com.mozgobolt.feature.compliance.domain.ScopedLegalHolds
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

// Raw GPS coordinates follow a DPIA-configurable operational TTL (72 hours default after shift
// end). Long-term employment records rely on Mt. § 134 shift summaries (shiftDurationSeconds on
// vehicle_assignments) rather than retaining raw telemetry tracks. A separate stale-session reaper
// ends abandoned assignments after 12 hours without accepted telemetry.
internal val LOCATION_RETENTION_PERIOD = 72.hours
internal val PARTITION_RETENTION_GRACE_PERIOD = 7.days
internal val PARTITION_RETENTION_PERIOD = LOCATION_RETENTION_PERIOD + PARTITION_RETENTION_GRACE_PERIOD

/**
 * Purges expired points from both the history table and its durable staging outbox, drains the
 * asynchronous `user_location_erasure_queue` in bounded chunks while honoring legal holds, and
 * maintains weekly `vehicle_locations` partitions.
 */
class VehicleLocationRetentionPurger(
    private val repository: VehicleLocationRepository,
    private val outbox: VehicleLocationHistoryOutboxRepository,
    private val tx: TransactionalRunner,
    private val backgroundScope: ApplicationBackgroundScope,
    private val checkInterval: Duration = DEFAULT_PURGE_CHECK_INTERVAL,
    private val retentionPeriod: Duration = LOCATION_RETENTION_PERIOD,
    private val partitionManager: VehicleLocationPartitionManager = NoOpVehicleLocationPartitionManager,
    private val partitionRetentionPeriod: Duration = retentionPeriod + PARTITION_RETENTION_GRACE_PERIOD,
    private val erasureCheckInterval: Duration = DEFAULT_ERASURE_CHECK_INTERVAL,
    private val batchSize: Int = DEFAULT_PURGE_BATCH_SIZE,
    private val maxBatchesPerRun: Int = DEFAULT_MAX_PURGE_BATCHES_PER_TICK,
    private val legalHoldChecker: LegalHoldChecker = NoOpLegalHoldChecker,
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
                when (val holdState = legalHoldChecker.findActiveHoldState()) {
                    ActiveLegalHoldState.Global -> {
                        logger.warn {
                            "Deferring vehicle_locations retention purge because a global active legal hold exists"
                        }
                        null
                    }

                    is ActiveLegalHoldState.Scoped -> {
                        val now = outbox.currentDatabaseTime()
                        val cutoff = now.minus(retentionPeriod.toJavaDuration())
                        val holdExclusions = holdState.holds
                        InitialPurgeBatch(
                            databaseNow = now,
                            deletedLocations =
                                purgeLocationsBatchInTx(
                                    repository = repository,
                                    cutoff = cutoff,
                                    batchSize = batchSize,
                                    exclusions = holdExclusions,
                                ),
                            deletedOutbox =
                                purgeOutboxBatchInTx(
                                    outbox = outbox,
                                    cutoff = cutoff,
                                    batchSize = batchSize,
                                    exclusions = holdExclusions,
                                ),
                            firstErasureBatch = eraseQueueBatchInTx(repository, batchSize, holdExclusions.userIds),
                        )
                    }
                }
            } ?: return 0
        val cutoff = initial.databaseNow.minus(retentionPeriod.toJavaDuration())
        val totalLocations = drainLocationBatches(cutoff, initial.deletedLocations)
        val totalOutbox = drainOutboxBatches(cutoff, initial.deletedOutbox)
        if (initial.firstErasureBatch != null) {
            drainRemainingUserErasureBatches()
        }
        dropExpiredPartitionsIfAllowed(initial.databaseNow)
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
                    when (val holdState = legalHoldChecker.findActiveHoldState()) {
                        ActiveLegalHoldState.Global -> {
                            null
                        }

                        is ActiveLegalHoldState.Scoped -> {
                            eraseQueueBatchInTx(
                                repository,
                                batchSize,
                                holdState.holds.userIds,
                            )
                        }
                    }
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
                when (val holdState = legalHoldChecker.findActiveHoldState()) {
                    ActiveLegalHoldState.Global -> {
                        0
                    }

                    is ActiveLegalHoldState.Scoped -> {
                        purgeLocationsBatchInTx(
                            repository = repository,
                            cutoff = cutoff,
                            batchSize = batchSize,
                            exclusions = holdState.holds,
                        )
                    }
                }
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
                when (val holdState = legalHoldChecker.findActiveHoldState()) {
                    ActiveLegalHoldState.Global -> {
                        0
                    }

                    is ActiveLegalHoldState.Scoped -> {
                        purgeOutboxBatchInTx(
                            outbox = outbox,
                            cutoff = cutoff,
                            batchSize = batchSize,
                            exclusions = holdState.holds,
                        )
                    }
                }
            }
        }

    private suspend fun dropExpiredPartitionsIfAllowed(databaseNow: Instant) {
        val holdScope =
            when (val holdState = legalHoldChecker.findActiveHoldState()) {
                ActiveLegalHoldState.Global -> {
                    logger.warn {
                        "Deferring vehicle_locations expired partition drop because a global active legal hold exists"
                    }
                    return
                }

                is ActiveLegalHoldState.Scoped -> {
                    holdState.holds
                }
            }
        val partitionCutoff = databaseNow.minus(partitionRetentionPeriod.toJavaDuration())
        if (holdScope.isEmpty) {
            partitionManager.dropExpiredPartitions(partitionCutoff)
        } else {
            partitionManager.dropExpiredPartitions(partitionCutoff, holdScope)
        }
    }

    private suspend fun drainRemainingUserErasureBatches() {
        var batches = 1
        while (batches < maxBatchesPerRun) {
            tx.transactional {
                setSystemRlsScopeInCurrentTransaction()
                when (val holdState = legalHoldChecker.findActiveHoldState()) {
                    ActiveLegalHoldState.Global -> {
                        null
                    }

                    is ActiveLegalHoldState.Scoped -> {
                        eraseQueueBatchInTx(
                            repository,
                            batchSize,
                            holdState.holds.userIds,
                        )
                    }
                }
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

private suspend fun purgeLocationsBatchInTx(
    repository: VehicleLocationRepository,
    cutoff: Instant,
    batchSize: Int,
    exclusions: ScopedLegalHolds,
): Int =
    if (exclusions.isEmpty) {
        repository.purgeOlderThanBatch(cutoff = cutoff, limit = batchSize)
    } else {
        repository.purgeOlderThanBatch(
            cutoff = cutoff,
            limit = batchSize,
            excludeUserIds = exclusions.userIds,
            excludeVehicleIds = exclusions.vehicleIds,
            excludeCompanyIds = exclusions.companyIds,
        )
    }

private suspend fun purgeOutboxBatchInTx(
    outbox: VehicleLocationHistoryOutboxRepository,
    cutoff: Instant,
    batchSize: Int,
    exclusions: ScopedLegalHolds,
): Int =
    if (exclusions.isEmpty) {
        outbox.purgeOlderThanBatch(cutoff = cutoff, limit = batchSize)
    } else {
        outbox.purgeOlderThanBatch(
            cutoff = cutoff,
            limit = batchSize,
            excludeUserIds = exclusions.userIds,
            excludeVehicleIds = exclusions.vehicleIds,
            excludeCompanyIds = exclusions.companyIds,
        )
    }

private suspend fun eraseQueueBatchInTx(
    repository: VehicleLocationRepository,
    batchSize: Int,
    heldUserIds: Set<Long>,
): Int? =
    if (heldUserIds.isEmpty()) {
        repository.eraseNextQueuedUserLocationsBatch(batchSize)
    } else {
        repository.eraseNextQueuedUserLocationsBatch(
            batchLimit = batchSize,
            excludeUserIds = heldUserIds,
        )
    }
