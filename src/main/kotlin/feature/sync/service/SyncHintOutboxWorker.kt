/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.sync.domain.SyncHintOutboxRepository
import com.mozgobolt.feature.sync.domain.SyncHintTransport
import com.mozgobolt.feature.sync.domain.model.SyncHint
import com.mozgobolt.feature.sync.domain.model.SyncHintOutboxDelivery
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration as JavaDuration
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}

class SyncHintOutboxWorker(
    private val repository: SyncHintOutboxRepository,
    private val tx: TransactionalRunner,
    transports: List<SyncHintTransport>,
    private val backgroundScope: ApplicationBackgroundScope,
    private val pollInterval: Duration = 5.seconds,
    private val leaseDuration: Duration = 5.minutes,
    private val batchSize: Int = 32,
) {
    private val transportsByTarget = transports.associateBy(SyncHintTransport::target)
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null

    init {
        require(pollInterval.isFinite() && pollInterval > Duration.ZERO) {
            "Sync hint outbox poll interval must be finite and positive"
        }
        require(leaseDuration.isFinite() && leaseDuration > Duration.ZERO) {
            "Sync hint outbox lease duration must be finite and positive"
        }
        require(batchSize > 0) { "Sync hint outbox batch size must be positive" }
        require(transportsByTarget.size == transports.size) {
            "Each sync hint delivery target must have exactly one transport"
        }
    }

    @Synchronized
    fun start() {
        if (transportsByTarget.isEmpty() || job?.isActive == true) return

        job =
            backgroundScope.launch(CoroutineName("sync-hint-outbox-worker")) {
                while (isActive) {
                    var claimed = 0
                    do {
                        runSuspendCatching { processAvailableOnce() }
                            .onSuccess { claimed = it }
                            .onError { failure ->
                                logger.warn {
                                    "Sync hint outbox poll failed (${failure.javaClass.simpleName}); retrying next poll"
                                }
                            }
                    } while (isActive && claimed >= batchSize)
                    withTimeoutOrNull(pollInterval) { wakeups.receive() }
                }
            }
    }

    /** Wakes a local worker after PostgreSQL reports a committed sync event. */
    fun wake() {
        wakeups.trySend(Unit)
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    suspend fun processAvailableOnce(): Int {
        if (transportsByTarget.isEmpty()) return 0

        val deliveries =
            tx.transactional {
                val now = repository.currentDatabaseTime()
                val leaseUntil = now.plus(leaseDuration.toJavaDuration())
                repository.purgeFailedBefore(now.minus(FAILED_DELIVERY_RETENTION))
                repository.claimBatch(
                    now = now,
                    leaseUntil = leaseUntil,
                    targets = transportsByTarget.keys,
                    limit = batchSize,
                )
            }

        coroutineScope {
            deliveries
                .groupBy { it.target to it.userId }
                .values
                .map { recipientDeliveries ->
                    async {
                        recipientDeliveries
                            .sortedBy(SyncHintOutboxDelivery::eventId)
                            .forEach { delivery -> deliver(delivery) }
                    }
                }
                .awaitAll()
        }
        return deliveries.size
    }

    private suspend fun deliver(delivery: SyncHintOutboxDelivery) {
        val transport =
            transportsByTarget[delivery.target]
                ?: run {
                    markFailed(delivery, "TRANSPORT_NOT_CONFIGURED")
                    return
                }

        val failure =
            runSuspendCatching {
                transport.publish(delivery.userId, SyncHint(eventId = delivery.eventId, originDeviceId = null))
            }.errorOrNull()

        if (failure == null) {
            val wasMarkedAttempted =
                tx.transactional {
                    repository.markAttempted(
                        delivery.id,
                        delivery.leaseToken,
                        repository.currentDatabaseTime(),
                    )
                }
            if (!wasMarkedAttempted) logLostLease(delivery)
            return
        }

        if (failure is CancellationException) throw failure
        if (failure !is Exception) throw failure

        val failureType = failure.javaClass.simpleName.take(MAX_FAILURE_TYPE_LENGTH)
        if (delivery.attemptCount >= MAX_ATTEMPTS) {
            markFailed(delivery, failureType)
            return
        }

        val wasScheduled =
            tx.transactional {
                val now = repository.currentDatabaseTime()
                repository.scheduleRetry(
                    id = delivery.id,
                    leaseToken = delivery.leaseToken,
                    now = now,
                    nextAttemptAt = now.plusSeconds(retryDelaySeconds(delivery.attemptCount)),
                    failureType = failureType,
                )
            }

        if (wasScheduled) {
            logger.warn {
                "Sync hint delivery will retry " +
                    "(eventId=${delivery.eventId}, userId=${delivery.userId}, target=${delivery.target}, " +
                    "failure=$failureType)"
            }
        } else {
            logLostLease(delivery)
        }
    }

    private suspend fun markFailed(
        delivery: SyncHintOutboxDelivery,
        failureType: String,
    ) {
        val wasMarkedFailed =
            tx.transactional {
                val now = repository.currentDatabaseTime()
                repository.markFailed(
                    id = delivery.id,
                    leaseToken = delivery.leaseToken,
                    now = now,
                    failedAt = now,
                    failureType = failureType,
                )
            }
        if (wasMarkedFailed) {
            logger.warn {
                "Sync hint delivery stopped retrying " +
                    "(eventId=${delivery.eventId}, userId=${delivery.userId}, target=${delivery.target}, " +
                    "failure=$failureType)"
            }
        } else {
            logLostLease(delivery)
        }
    }

    private fun logLostLease(delivery: SyncHintOutboxDelivery) {
        logger.info {
            "Sync hint outbox lease expired before completion " +
                "(eventId=${delivery.eventId}, userId=${delivery.userId}, target=${delivery.target})"
        }
    }

    private fun retryDelaySeconds(attemptCount: Int): Long {
        val exponent = (attemptCount - 1).coerceIn(0, MAX_RETRY_EXPONENT)
        return (1L shl exponent).coerceAtMost(MAX_RETRY_DELAY_SECONDS)
    }

    private companion object {
        const val MAX_ATTEMPTS = 8
        const val MAX_FAILURE_TYPE_LENGTH = 100
        const val MAX_RETRY_EXPONENT = 8
        const val MAX_RETRY_DELAY_SECONDS = 300L
        val FAILED_DELIVERY_RETENTION: JavaDuration = JavaDuration.ofDays(7)
    }
}
