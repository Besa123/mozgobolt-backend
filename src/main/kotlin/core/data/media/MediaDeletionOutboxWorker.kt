/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.media.ClaimedMediaDeletionBatch
import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.media.MediaDeletionFailure
import com.mozgobolt.core.domain.media.MediaDeletionOutboxItem
import com.mozgobolt.core.domain.media.MediaDeletionOutboxRepository
import com.mozgobolt.core.resilience.outboxRetryDelayMillis
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.defaultPerHostJitter
import com.mozgobolt.core.utility.functions.runSuspendCatching
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}
private val DEFAULT_POLL_INTERVAL = 5.seconds
private val DEFAULT_LEASE_DURATION = 5.minutes
private const val DEFAULT_BATCH_SIZE = 100
private const val JITTER_DIVISOR = 4
private const val MAX_FAILURE_TYPE_LENGTH = 100
private const val PARTIAL_DELETION_FAILURE_TYPE = "PartialObjectDeletionFailure"
internal const val MEDIA_DELETION_OUTBOX_MAX_ATTEMPTS = 10

class MediaDeletionOutboxWorker(
    private val outbox: MediaDeletionOutboxRepository,
    private val imageStorage: ImageStorage,
    private val tx: TransactionalRunner,
    private val backgroundScope: ApplicationBackgroundScope,
    private val pollInterval: Duration = DEFAULT_POLL_INTERVAL,
    private val leaseDuration: Duration = DEFAULT_LEASE_DURATION,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val maxAttempts: Int = MEDIA_DELETION_OUTBOX_MAX_ATTEMPTS,
    private val initialDelay: Duration = defaultPerHostJitter(pollInterval / 2),
    private val pollJitter: () -> Duration = { defaultPerHostJitter(pollInterval / JITTER_DIVISOR) },
    private val retryDelayMillis: (Int) -> Long = { attempt -> outboxRetryDelayMillis(attempt) },
) {
    private var job: Job? = null

    init {
        require(pollInterval.isFinite() && pollInterval > Duration.ZERO) {
            "Media deletion outbox poll interval must be finite and positive"
        }
        require(leaseDuration.isFinite() && leaseDuration > Duration.ZERO) {
            "Media deletion outbox lease duration must be finite and positive"
        }
        require(batchSize > 0) { "Media deletion outbox batch size must be positive" }
        require(maxAttempts > 0) { "Media deletion outbox maxAttempts must be positive" }
        require(initialDelay.isFinite() && !initialDelay.isNegative()) {
            "Media deletion outbox initial delay must be finite and non-negative"
        }
    }

    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        job =
            backgroundScope.launch(CoroutineName("media-deletion-outbox-worker")) {
                if (initialDelay > Duration.ZERO) {
                    delay(initialDelay)
                }
                while (isActive) {
                    runPollIteration()
                }
            }
    }

    suspend fun processAvailableOnce(): Int {
        val claimed =
            tx.transactional {
                val now = outbox.currentDatabaseTime()
                outbox.claimBatch(
                    limit = batchSize,
                    now = now,
                    leaseDuration = leaseDuration.toJavaDuration(),
                )
            }
        if (claimed.items.isEmpty()) return 0

        val keys = claimed.items.map(MediaDeletionOutboxItem::storageKey)
        runSuspendCatching { imageStorage.deleteKeys(keys) }.foldSuspend(
            onSuccess = { failedKeys ->
                recordPartialOrFullOutcome(claimed, failedKeys)
            },
            onError = { failure ->
                recordTotalFailure(claimed, failure)
            },
        )
        return claimed.items.size
    }

    private suspend fun runPollIteration() {
        var processedCount = 0
        runSuspendCatching { processAvailableOnce() }
            .onSuccess { processedCount = it }
            .onError { failure ->
                logger.warn {
                    "Media deletion outbox poll failed (${failure.javaClass.simpleName}); retrying"
                }
            }
        if (processedCount < batchSize) {
            val jitter = pollJitter().coerceAtLeast(Duration.ZERO)
            delay(pollInterval + jitter)
        }
    }

    private suspend fun recordPartialOrFullOutcome(
        claimed: ClaimedMediaDeletionBatch,
        failedKeys: Set<String>,
    ) {
        val (failedItems, succeededItems) = claimed.items.partition { it.storageKey in failedKeys }
        tx.transactional {
            if (succeededItems.isNotEmpty()) {
                outbox.deleteByIds(
                    ids = succeededItems.map(MediaDeletionOutboxItem::id),
                    leaseToken = claimed.leaseToken,
                )
            }
            if (failedItems.isNotEmpty()) {
                recordItemFailures(
                    items = failedItems,
                    leaseToken = claimed.leaseToken,
                    failureType = PARTIAL_DELETION_FAILURE_TYPE,
                )
            }
        }
    }

    private suspend fun recordTotalFailure(
        claimed: ClaimedMediaDeletionBatch,
        failure: Throwable,
    ) {
        val failureType = failure.javaClass.simpleName.take(MAX_FAILURE_TYPE_LENGTH)
        logger.warn { "Media deletion batch failed ($failureType); scheduling retry" }
        tx.transactional {
            recordItemFailures(
                items = claimed.items,
                leaseToken = claimed.leaseToken,
                failureType = failureType,
            )
        }
    }

    private suspend fun recordItemFailures(
        items: List<MediaDeletionOutboxItem>,
        leaseToken: String,
        failureType: String,
    ) {
        val now = outbox.currentDatabaseTime()
        val failures =
            items.map { item ->
                val updatedAttemptCount = item.attemptCount + 1
                val nextAttemptAt = now.plusMillis(retryDelayMillis(updatedAttemptCount))
                MediaDeletionFailure(
                    id = item.id,
                    nextAttemptAt = nextAttemptAt,
                    failureType = failureType,
                )
            }
        outbox.recordFailures(
            failures = failures,
            leaseToken = leaseToken,
            now = now,
            maxAttempts = maxAttempts,
        )
    }
}
