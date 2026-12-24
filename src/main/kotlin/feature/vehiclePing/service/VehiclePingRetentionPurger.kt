/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehiclePing.service

import com.mozgobolt.core.database.DEFAULT_MAX_PURGE_BATCHES_PER_TICK
import com.mozgobolt.core.database.DEFAULT_PURGE_BATCH_SIZE
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.drainChunkedBatchesAcrossTransactions
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingRepository
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}
private val DEFAULT_PURGE_CHECK_INTERVAL = 1.minutes

class VehiclePingRetentionPurger(
    private val repository: VehiclePingRepository,
    private val tx: TransactionalRunner,
    private val backgroundScope: ApplicationBackgroundScope,
    private val checkInterval: Duration = DEFAULT_PURGE_CHECK_INTERVAL,
    private val retentionPeriod: Duration = PING_COOLDOWN,
    private val batchSize: Int = DEFAULT_PURGE_BATCH_SIZE,
    private val maxBatchesPerRun: Int = DEFAULT_MAX_PURGE_BATCHES_PER_TICK,
) {
    init {
        require(checkInterval.isFinite() && checkInterval > Duration.ZERO) {
            "Vehicle-ping purge interval must be finite and positive"
        }
        require(retentionPeriod.isFinite() && retentionPeriod > Duration.ZERO) {
            "Vehicle-ping retention period must be finite and positive"
        }
        require(batchSize > 0) { "Vehicle-ping purge batch size must be positive" }
        require(maxBatchesPerRun > 0) { "Vehicle-ping purge max batches per run must be positive" }
    }

    private var job: Job? = null

    @Synchronized
    fun start() {
        if (job?.isActive == true) return

        job =
            backgroundScope.launch(CoroutineName("vehicle-ping-retention-purger")) {
                while (isActive) {
                    runSuspendCatching { purge() }
                        .onError {
                            logger.error(it) { "Failed to purge expired vehicle ping state; retrying next interval" }
                        }
                    delay(checkInterval)
                }
            }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    suspend fun purge(): Int =
        drainChunkedBatchesAcrossTransactions(
            batchLimit = batchSize,
            maxBatches = maxBatchesPerRun,
        ) {
            tx.transactional {
                val cutoff = repository.currentDatabaseTime().minus(retentionPeriod.toJavaDuration())
                repository.purgeOlderThanBatch(cutoff = cutoff, limit = batchSize)
            }
        }
}
