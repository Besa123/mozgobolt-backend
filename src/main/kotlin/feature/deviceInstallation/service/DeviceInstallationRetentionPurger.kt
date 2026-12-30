/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.service

import com.mozgobolt.core.database.DEFAULT_MAX_PURGE_BATCHES_PER_TICK
import com.mozgobolt.core.database.DEFAULT_PURGE_BATCH_SIZE
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.drainChunkedBatchesAcrossTransactions
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.compliance.domain.ActiveLegalHoldState
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.NoOpLegalHoldChecker
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationRepository
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}
private val DEFAULT_PURGE_CHECK_INTERVAL = 24.hours
internal const val DEFAULT_DEVICE_INSTALLATION_IDLE_DAYS = 90

/**
 * Purges idle `device_installations` rows in bounded chunked transactions (default 90-day idle
 * window) while respecting active legal holds (`Infotv. § 61(6)-(7)`).
 */
class DeviceInstallationRetentionPurger(
    private val repository: DeviceInstallationRepository,
    private val tx: TransactionalRunner,
    private val backgroundScope: ApplicationBackgroundScope,
    private val checkInterval: Duration = DEFAULT_PURGE_CHECK_INTERVAL,
    private val retentionPeriod: Duration = DEFAULT_DEVICE_INSTALLATION_IDLE_DAYS.days,
    private val batchSize: Int = DEFAULT_PURGE_BATCH_SIZE,
    private val maxBatchesPerRun: Int = DEFAULT_MAX_PURGE_BATCHES_PER_TICK,
    private val legalHoldChecker: LegalHoldChecker = NoOpLegalHoldChecker,
) {
    init {
        require(checkInterval.isFinite() && checkInterval > Duration.ZERO) {
            "Device installation purge interval must be finite and positive"
        }
        require(retentionPeriod.isFinite() && retentionPeriod > Duration.ZERO) {
            "Device installation retention period must be finite and positive"
        }
        require(batchSize > 0) { "Device installation purge batch size must be positive" }
        require(maxBatchesPerRun > 0) { "Device installation purge max batches per run must be positive" }
    }

    private var job: Job? = null

    @Synchronized
    fun start() {
        if (job?.isActive == true) return

        job =
            backgroundScope.launch(CoroutineName("device-installation-retention-purger")) {
                while (isActive) {
                    delay(checkInterval)
                    runSuspendCatching { purge() }
                        .onError { failure ->
                            logger.error(failure) {
                                "Failed to purge idle device installations; retrying next interval"
                            }
                        }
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
                when (val holdState = legalHoldChecker.findActiveHoldState()) {
                    ActiveLegalHoldState.Global -> {
                        logger.warn {
                            "Deferring device_installations retention purge because a global active legal hold exists"
                        }
                        0
                    }

                    is ActiveLegalHoldState.Scoped -> {
                        val cutoff = repository.currentDatabaseTime().minus(retentionPeriod.toJavaDuration())
                        repository.deleteIdleBefore(
                            cutoff = cutoff,
                            excludeUserIds = holdState.holds.userIds,
                            limit = batchSize,
                        )
                    }
                }
            }
        }
}
