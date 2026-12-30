/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.database.DEFAULT_MAX_PURGE_BATCHES_PER_TICK
import com.mozgobolt.core.database.DEFAULT_PURGE_BATCH_SIZE
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.drainChunkedBatchesAcrossTransactions
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.compliance.domain.ActiveLegalHoldState
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.NoOpLegalHoldChecker
import com.mozgobolt.feature.user.domain.UserEmailOutboxRepository
import com.mozgobolt.feature.user.domain.UserRepository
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
private val DEFAULT_PURGE_CHECK_INTERVAL = 1.hours
internal val ONE_TIME_TOKEN_RETENTION_PERIOD = 7.days

class UserSecurityDataRetentionPurger(
    private val userRepository: UserRepository,
    private val emailOutboxRepository: UserEmailOutboxRepository,
    private val tx: TransactionalRunner,
    private val backgroundScope: ApplicationBackgroundScope,
    private val checkInterval: Duration = DEFAULT_PURGE_CHECK_INTERVAL,
    private val batchSize: Int = DEFAULT_PURGE_BATCH_SIZE,
    private val maxBatchesPerRun: Int = DEFAULT_MAX_PURGE_BATCHES_PER_TICK,
    private val legalHoldChecker: LegalHoldChecker = NoOpLegalHoldChecker,
) {
    init {
        require(checkInterval.isFinite() && checkInterval > Duration.ZERO) {
            "User security data purge interval must be finite and positive"
        }
        require(batchSize > 0) { "User security data purge batch size must be positive" }
        require(maxBatchesPerRun > 0) { "User security data purge max batches per run must be positive" }
    }

    private var job: Job? = null

    @Synchronized
    fun start() {
        if (job?.isActive == true) return

        job =
            backgroundScope.launch(CoroutineName("user-security-data-retention-purger")) {
                while (isActive) {
                    runSuspendCatching { purge() }
                        .onError { failure ->
                            logger.error(failure) {
                                "Failed to purge expired authentication data; retrying next interval"
                            }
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

    suspend fun purge(): Int {
        val (databaseNow, firstTokens, firstOutbox) = runInitialPurgeBatch() ?: return 0
        val tokenCutoff = databaseNow.minus(ONE_TIME_TOKEN_RETENTION_PERIOD.toJavaDuration())
        val totalTokens =
            drainChunkedBatchesAcrossTransactions(
                batchLimit = batchSize,
                maxBatches = maxBatchesPerRun,
                firstBatchCount = firstTokens,
            ) {
                purgeBatchUnlessGlobalHold { heldUserIds ->
                    purgeTokensBatchInTx(databaseNow, tokenCutoff, heldUserIds)
                }
            }
        val totalOutbox =
            drainChunkedBatchesAcrossTransactions(
                batchLimit = batchSize,
                maxBatches = maxBatchesPerRun,
                firstBatchCount = firstOutbox,
            ) {
                purgeBatchUnlessGlobalHold { heldUserIds ->
                    purgeOutboxBatchInTx(databaseNow, heldUserIds)
                }
            }
        return totalTokens + totalOutbox
    }

    private suspend fun runInitialPurgeBatch(): Triple<java.time.Instant, Int, Int>? =
        tx.transactional {
            when (val holdState = legalHoldChecker.findActiveHoldState()) {
                ActiveLegalHoldState.Global -> {
                    logger.warn {
                        "Deferring user security data retention purge because a global active legal hold exists"
                    }
                    null
                }

                is ActiveLegalHoldState.Scoped -> {
                    val now = userRepository.currentDatabaseTime()
                    val cutoff = now.minus(ONE_TIME_TOKEN_RETENTION_PERIOD.toJavaDuration())
                    val heldUserIds = holdState.holds.userIds
                    Triple(
                        now,
                        purgeTokensBatchInTx(now, cutoff, heldUserIds),
                        purgeOutboxBatchInTx(now, heldUserIds),
                    )
                }
            }
        }

    private suspend fun purgeBatchUnlessGlobalHold(block: suspend (heldUserIds: Set<Long>) -> Int): Int =
        tx.transactional {
            when (val holdState = legalHoldChecker.findActiveHoldState()) {
                ActiveLegalHoldState.Global -> 0
                is ActiveLegalHoldState.Scoped -> block(holdState.holds.userIds)
            }
        }

    private suspend fun purgeTokensBatchInTx(
        databaseNow: java.time.Instant,
        tokenCutoff: java.time.Instant,
        heldUserIds: Set<Long>,
    ): Int =
        if (heldUserIds.isEmpty()) {
            userRepository.purgeExpiredAuthenticationTokensBatch(databaseNow, tokenCutoff, batchSize)
        } else {
            userRepository.purgeExpiredAuthenticationTokensBatch(
                databaseNow = databaseNow,
                oneTimeTokenRetentionCutoff = tokenCutoff,
                limit = batchSize,
                excludeUserIds = heldUserIds,
            )
        }

    private suspend fun purgeOutboxBatchInTx(
        databaseNow: java.time.Instant,
        heldUserIds: Set<Long>,
    ): Int =
        if (heldUserIds.isEmpty()) {
            emailOutboxRepository.purgeExpiredBatch(databaseNow, batchSize)
        } else {
            emailOutboxRepository.purgeExpiredBatch(
                now = databaseNow,
                limit = batchSize,
                excludeUserIds = heldUserIds,
            )
        }
}
