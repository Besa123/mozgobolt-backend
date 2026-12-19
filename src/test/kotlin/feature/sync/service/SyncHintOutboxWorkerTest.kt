/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.service

import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.observability.CorrelationId
import com.mozgobolt.core.resilience.outboxRetryDelayMillis
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.sync.domain.SyncHintOutboxRepository
import com.mozgobolt.feature.sync.domain.SyncHintTransport
import com.mozgobolt.feature.sync.domain.model.SyncEvent
import com.mozgobolt.feature.sync.domain.model.SyncHint
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget
import com.mozgobolt.feature.sync.domain.model.SyncHintOutboxDelivery
import kotlinx.coroutines.runBlocking
import org.slf4j.MDC
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration as KotlinDuration

class SyncHintOutboxWorkerTest {
    private val databaseNow = Instant.parse("2030-01-02T03:04:05Z")

    private data class RetrySchedule(
        val now: Instant,
        val nextAttemptAt: Instant,
        val failureType: String,
    )

    private data class FailedDelivery(
        val now: Instant,
        val failedAt: Instant,
        val failureType: String,
    )

    private data class UserDelivery(
        val id: Long,
        val userId: Long,
        val eventId: Long,
        val leaseToken: String,
        val attemptCount: Int,
        val correlationId: String? = null,
    )

    private class DirectTransactionalRunner : TransactionalRunner {
        override suspend fun <T> transactional(block: suspend () -> T): T = block()

        override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T =
            transactional { block().value }
    }

    private class RecordingOutboxRepository(
        private val databaseNow: Instant,
        private val deliveries: List<UserDelivery>,
    ) : SyncHintOutboxRepository {
        var claimTime: Instant? = null
            private set
        var claimedLeaseUntil: Instant? = null
            private set
        var claimTargets: Set<SyncHintDeliveryTarget>? = null
            private set
        var claimLimit: Int? = null
            private set
        var failedRetentionCutoff: Instant? = null
            private set
        var attemptedAt: Instant? = null
            private set
        var retrySchedule: RetrySchedule? = null
            private set
        var failedDelivery: FailedDelivery? = null
            private set

        override suspend fun currentDatabaseTime(): Instant = databaseNow

        override suspend fun enqueue(
            events: List<SyncEvent>,
            targets: Set<SyncHintDeliveryTarget>,
        ) = error("not exercised")

        override suspend fun claimBatch(
            now: Instant,
            leaseUntil: Instant,
            targets: Set<SyncHintDeliveryTarget>,
            limit: Int,
        ): List<SyncHintOutboxDelivery> {
            claimTime = now
            claimedLeaseUntil = leaseUntil
            claimTargets = targets
            claimLimit = limit
            return deliveries
                .filter { SyncHintDeliveryTarget.PUBNUB in targets }
                .map { delivery ->
                    SyncHintOutboxDelivery(
                        id = delivery.id,
                        userId = delivery.userId,
                        eventId = delivery.eventId,
                        target = SyncHintDeliveryTarget.PUBNUB,
                        leaseToken = delivery.leaseToken,
                        attemptCount = delivery.attemptCount,
                        correlationId = delivery.correlationId,
                    )
                }
        }

        override suspend fun markAttempted(
            id: Long,
            leaseToken: String,
            now: Instant,
        ): Boolean {
            attemptedAt = now
            return true
        }

        override suspend fun scheduleRetry(
            id: Long,
            leaseToken: String,
            now: Instant,
            nextAttemptAt: Instant,
            failureType: String,
        ): Boolean {
            retrySchedule = RetrySchedule(now, nextAttemptAt, failureType)
            return true
        }

        override suspend fun markFailed(
            id: Long,
            leaseToken: String,
            now: Instant,
            failedAt: Instant,
            failureType: String,
        ): Boolean {
            failedDelivery = FailedDelivery(now, failedAt, failureType)
            return true
        }

        override suspend fun purgeFailedBefore(cutoff: Instant): Int {
            failedRetentionCutoff = cutoff
            return 0
        }
    }

    private class RecordingTransport(
        private val failureToThrow: Throwable? = null,
    ) : SyncHintTransport {
        override val target: SyncHintDeliveryTarget = SyncHintDeliveryTarget.PUBNUB
        var attemptCount = 0
            private set
        var lastPublishMdcCorrelationId: String? = null
            private set

        override suspend fun publish(
            userId: Long,
            hint: SyncHint,
        ) {
            attemptCount++
            lastPublishMdcCorrelationId = MDC.get(CorrelationId.MDC_KEY)
            failureToThrow?.let { throw it }
        }
    }

    private fun worker(
        repository: RecordingOutboxRepository,
        backgroundScope: ApplicationBackgroundScope,
        transports: List<SyncHintTransport> = listOf(RecordingTransport()),
        pollInterval: KotlinDuration = 5.seconds,
        leaseDuration: KotlinDuration = 5.minutes,
        batchSize: Int = 32,
        retryDelayMillis: (Int) -> Long = { attempt -> outboxRetryDelayMillis(attempt) { cap -> cap } },
    ) = SyncHintOutboxWorker(
        repository = repository,
        tx = DirectTransactionalRunner(),
        transports = transports,
        backgroundScope = backgroundScope,
        pollInterval = pollInterval,
        leaseDuration = leaseDuration,
        batchSize = batchSize,
        retryDelayMillis = retryDelayMillis,
    )

    @Test
    fun `invalid worker bounds are rejected and missing transports do not claim work`() =
        runBlocking {
            val backgroundScope = ApplicationBackgroundScope()
            val repository = RecordingOutboxRepository(databaseNow, emptyList())
            try {
                assertFailsWith<IllegalArgumentException> {
                    worker(repository, backgroundScope, pollInterval = KotlinDuration.ZERO)
                }
                assertFailsWith<IllegalArgumentException> {
                    worker(repository, backgroundScope, leaseDuration = KotlinDuration.INFINITE)
                }
                assertFailsWith<IllegalArgumentException> {
                    worker(repository, backgroundScope, batchSize = 0)
                }
                assertFailsWith<IllegalArgumentException> {
                    worker(
                        repository,
                        backgroundScope,
                        transports = listOf(RecordingTransport(), RecordingTransport()),
                    )
                }

                assertEquals(0, worker(repository, backgroundScope, transports = emptyList()).processAvailableOnce())
                assertNull(repository.claimTime)
            } finally {
                backgroundScope.cancel()
            }
        }

    @Test
    fun `claim retry and retention timestamps use the repository clock`() =
        runBlocking {
            val repository =
                RecordingOutboxRepository(
                    databaseNow,
                    listOf(UserDelivery(id = 1, userId = 7, eventId = 42, leaseToken = "lease", attemptCount = 1)),
                )
            val worker =
                SyncHintOutboxWorker(
                    repository = repository,
                    tx = DirectTransactionalRunner(),
                    transports = listOf(RecordingTransport(IOException("provider unavailable"))),
                    backgroundScope = ApplicationBackgroundScope(),
                    retryDelayMillis = { attempt -> outboxRetryDelayMillis(attempt) { cap -> cap } },
                )

            assertEquals(1, worker.processAvailableOnce())

            assertEquals(databaseNow, repository.claimTime)
            assertEquals(databaseNow.plusSeconds(5 * 60), repository.claimedLeaseUntil)
            assertEquals(setOf(SyncHintDeliveryTarget.PUBNUB), repository.claimTargets)
            assertEquals(32, repository.claimLimit)
            assertEquals(databaseNow.minus(Duration.ofDays(7)), repository.failedRetentionCutoff)
            assertEquals(
                RetrySchedule(
                    now = databaseNow,
                    nextAttemptAt = databaseNow.plusSeconds(1),
                    failureType = "IOException",
                ),
                repository.retrySchedule,
            )
        }

    @Test
    fun `successful attempt acknowledgement and terminal failure use repository time`() =
        runBlocking {
            val successfulRepository =
                RecordingOutboxRepository(
                    databaseNow,
                    listOf(UserDelivery(id = 1, userId = 7, eventId = 42, leaseToken = "lease", attemptCount = 1)),
                )
            val successfulWorker =
                SyncHintOutboxWorker(
                    repository = successfulRepository,
                    tx = DirectTransactionalRunner(),
                    transports = listOf(RecordingTransport()),
                    backgroundScope = ApplicationBackgroundScope(),
                    retryDelayMillis = { attempt -> outboxRetryDelayMillis(attempt) { cap -> cap } },
                )

            successfulWorker.processAvailableOnce()

            assertEquals(databaseNow, successfulRepository.attemptedAt)

            val terminalRepository =
                RecordingOutboxRepository(
                    databaseNow,
                    listOf(UserDelivery(id = 2, userId = 7, eventId = 43, leaseToken = "lease", attemptCount = 8)),
                )
            val terminalWorker =
                SyncHintOutboxWorker(
                    repository = terminalRepository,
                    tx = DirectTransactionalRunner(),
                    transports = listOf(RecordingTransport(IOException("provider unavailable"))),
                    backgroundScope = ApplicationBackgroundScope(),
                    retryDelayMillis = { attempt -> outboxRetryDelayMillis(attempt) { cap -> cap } },
                )

            terminalWorker.processAvailableOnce()

            assertEquals(
                FailedDelivery(
                    now = databaseNow,
                    failedAt = databaseNow,
                    failureType = "IOException",
                ),
                terminalRepository.failedDelivery,
            )
        }

    @Test
    fun `delivery restores its correlation id into the worker MDC`() =
        runBlocking {
            val transport = RecordingTransport()
            val repository =
                RecordingOutboxRepository(
                    databaseNow,
                    listOf(
                        UserDelivery(
                            id = 1,
                            userId = 7,
                            eventId = 42,
                            leaseToken = "lease",
                            attemptCount = 1,
                            correlationId = "corr-1",
                        ),
                    ),
                )
            val worker =
                SyncHintOutboxWorker(
                    repository = repository,
                    tx = DirectTransactionalRunner(),
                    transports = listOf(transport),
                    backgroundScope = ApplicationBackgroundScope(),
                    retryDelayMillis = { attempt -> outboxRetryDelayMillis(attempt) { cap -> cap } },
                )

            MDC.remove(CorrelationId.MDC_KEY)
            assertEquals(1, worker.processAvailableOnce())
            assertEquals("corr-1", transport.lastPublishMdcCorrelationId)
            assertNull(MDC.get(CorrelationId.MDC_KEY))
        }

    @Test
    fun `delivery degrades invalid correlation id without failing the batch`() =
        runBlocking {
            val transport = RecordingTransport()
            val repository =
                RecordingOutboxRepository(
                    databaseNow,
                    listOf(
                        UserDelivery(
                            id = 2,
                            userId = 7,
                            eventId = 43,
                            leaseToken = "lease-2",
                            attemptCount = 1,
                            correlationId = "bad\nid",
                        ),
                    ),
                )
            val worker =
                SyncHintOutboxWorker(
                    repository = repository,
                    tx = DirectTransactionalRunner(),
                    transports = listOf(transport),
                    backgroundScope = ApplicationBackgroundScope(),
                    retryDelayMillis = { attempt -> outboxRetryDelayMillis(attempt) { cap -> cap } },
                )

            MDC.remove(CorrelationId.MDC_KEY)
            assertEquals(1, worker.processAvailableOnce())
            assertNull(transport.lastPublishMdcCorrelationId)
            assertNull(MDC.get(CorrelationId.MDC_KEY))
        }
}
