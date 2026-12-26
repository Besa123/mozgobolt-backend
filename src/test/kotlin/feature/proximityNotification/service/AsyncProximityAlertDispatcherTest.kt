/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.service

import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.proximityNotification.domain.ProximityAlertService
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertBatch
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertPoint
import com.mozgobolt.feature.vehicleTracking.domain.ProximityMetrics
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class AsyncProximityAlertDispatcherTest {
    @Test
    fun `evaluateBatch returns without waiting for slow delegate and processes asynchronously`() =
        runBlocking {
            val delegateStarted = CompletableDeferred<Unit>()
            val allowDelegateFinish = CompletableDeferred<Unit>()
            val evaluatedBatches = CopyOnWriteArrayList<Long>()
            val scope = ApplicationBackgroundScope()
            val dispatcher =
                AsyncProximityAlertDispatcher(
                    delegate =
                        object : ProximityAlertService {
                            override suspend fun evaluateBatch(batch: ProximityAlertBatch) {
                                delegateStarted.complete(Unit)
                                allowDelegateFinish.await()
                                evaluatedBatches.add(batch.vehicleId)
                            }
                        },
                    backgroundScope = scope,
                )

            try {
                withTimeout(1_000) {
                    dispatcher.evaluateBatch(sampleBatch(vehicleId = 42L))
                }
                assertFalse(
                    evaluatedBatches.contains(42L),
                    "evaluateBatch must return before slow delegate work completes",
                )
                withTimeout(2_000) { delegateStarted.await() }
                allowDelegateFinish.complete(Unit)
                withTimeout(2_000) {
                    while (!evaluatedBatches.contains(42L)) {
                        yield()
                    }
                }
            } finally {
                dispatcher.stop()
                scope.cancel()
            }
        }

    @Test
    fun `overflowing bounded queue drops excess batches and records dropped metric`() =
        runBlocking {
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val processed = AtomicInteger(0)
            val dropped = AtomicInteger(0)
            val scope = ApplicationBackgroundScope()
            val metrics =
                object : ProximityMetrics {
                    override fun recordProximityAlertEvaluation(elapsedNanos: Long) = Unit

                    override fun recordProximityCandidateLookup(elapsedNanos: Long) = Unit

                    override fun recordProximityCandidatePartition(elapsedNanos: Long) = Unit

                    override fun recordProximityStateChunk(elapsedNanos: Long) = Unit

                    override fun recordProximityNotificationDispatch(elapsedNanos: Long) = Unit

                    override fun recordProximityAlertDropped() {
                        dropped.incrementAndGet()
                    }
                }
            val dispatcher =
                AsyncProximityAlertDispatcher(
                    delegate =
                        object : ProximityAlertService {
                            override suspend fun evaluateBatch(batch: ProximityAlertBatch) {
                                if (batch.vehicleId == 1L) {
                                    firstStarted.complete(Unit)
                                    releaseFirst.await()
                                }
                                processed.incrementAndGet()
                            }
                        },
                    backgroundScope = scope,
                    metrics = metrics,
                    queueCapacity = 2,
                )

            try {
                dispatcher.evaluateBatch(sampleBatch(vehicleId = 1L))
                withTimeout(2_000) { firstStarted.await() }
                repeat(10) { offset ->
                    dispatcher.evaluateBatch(sampleBatch(vehicleId = 2L + offset))
                }
                assertEquals(8, dropped.get(), "excess batches beyond bounded capacity must be dropped")
                releaseFirst.complete(Unit)
                withTimeout(2_000) {
                    while (processed.get() < 3) {
                        yield()
                    }
                }
            } finally {
                dispatcher.stop()
                scope.cancel()
            }
        }

    @Test
    fun `rapid back-to-back batches preserve FIFO ordering when delegate is slow`() =
        runBlocking {
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val evaluatedSequences = CopyOnWriteArrayList<Long>()
            val scope = ApplicationBackgroundScope()
            val dispatcher =
                AsyncProximityAlertDispatcher(
                    delegate =
                        object : ProximityAlertService {
                            override suspend fun evaluateBatch(batch: ProximityAlertBatch) {
                                if (batch.latestReservedLocationSequence == 1L) {
                                    firstStarted.complete(Unit)
                                    releaseFirst.await()
                                }
                                evaluatedSequences.add(batch.latestReservedLocationSequence)
                            }
                        },
                    backgroundScope = scope,
                )

            try {
                dispatcher.evaluateBatch(
                    ProximityAlertBatch(
                        vehicleId = 7L,
                        assignmentId = 70L,
                        companyId = 1L,
                        latestReservedLocationSequence = 1L,
                        points = listOf(ProximityAlertPoint(1L, GeoPoint(47.4979, 19.0402))),
                    ),
                )
                withTimeout(2_000) { firstStarted.await() }
                (2L..5L).forEach { seq ->
                    dispatcher.evaluateBatch(
                        ProximityAlertBatch(
                            vehicleId = 7L,
                            assignmentId = 70L,
                            companyId = 1L,
                            latestReservedLocationSequence = seq,
                            points = listOf(ProximityAlertPoint(seq, GeoPoint(47.4979, 19.0402))),
                        ),
                    )
                }
                releaseFirst.complete(Unit)
                withTimeout(2_000) {
                    while (evaluatedSequences.size < 5) {
                        yield()
                    }
                }
                assertEquals(listOf(1L, 2L, 3L, 4L, 5L), evaluatedSequences.toList())
            } finally {
                dispatcher.stop()
                scope.cancel()
            }
        }

    @Test
    fun `drainAndStop waits for queued batches to finish without cancelling worker`() =
        runBlocking {
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val evaluatedBatches = CopyOnWriteArrayList<Long>()
            val workerCancelled = AtomicBoolean(false)
            val scope = ApplicationBackgroundScope()
            val dispatcher =
                AsyncProximityAlertDispatcher(
                    delegate =
                        object : ProximityAlertService {
                            override suspend fun evaluateBatch(batch: ProximityAlertBatch) {
                                try {
                                    if (batch.vehicleId == 1L) {
                                        firstStarted.complete(Unit)
                                        releaseFirst.await()
                                    }
                                    evaluatedBatches.add(batch.vehicleId)
                                } catch (cancelled: CancellationException) {
                                    workerCancelled.set(true)
                                    throw cancelled
                                }
                            }
                        },
                    backgroundScope = scope,
                )

            try {
                dispatcher.evaluateBatch(sampleBatch(vehicleId = 1L))
                withTimeout(2_000) { firstStarted.await() }
                dispatcher.evaluateBatch(sampleBatch(vehicleId = 2L))
                dispatcher.evaluateBatch(sampleBatch(vehicleId = 3L))

                val drainJob =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        dispatcher.drainAndStop(timeout = 2.seconds)
                    }
                releaseFirst.complete(Unit)
                withTimeout(2_000) { drainJob.await() }

                assertEquals(listOf(1L, 2L, 3L), evaluatedBatches.toList())
                assertFalse(workerCancelled.get(), "worker must not be cancelled when drain finishes before timeout")
            } finally {
                dispatcher.stop()
                scope.cancel()
            }
        }

    @Test
    fun `evaluateBatch after drainAndStop starts drops cleanly and increments dropped metric`() =
        runBlocking {
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val dropped = AtomicInteger(0)
            val evaluatedBatches = CopyOnWriteArrayList<Long>()
            val scope = ApplicationBackgroundScope()
            val dispatcher =
                AsyncProximityAlertDispatcher(
                    delegate =
                        object : ProximityAlertService {
                            override suspend fun evaluateBatch(batch: ProximityAlertBatch) {
                                if (batch.vehicleId == 1L) {
                                    firstStarted.complete(Unit)
                                    releaseFirst.await()
                                }
                                evaluatedBatches.add(batch.vehicleId)
                            }
                        },
                    backgroundScope = scope,
                    metrics = droppedCountingMetrics(dropped),
                )

            try {
                dispatcher.evaluateBatch(sampleBatch(vehicleId = 1L))
                withTimeout(2_000) { firstStarted.await() }

                val drainJob =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        dispatcher.drainAndStop(timeout = 2.seconds)
                    }

                dispatcher.evaluateBatch(sampleBatch(vehicleId = 2L))
                assertEquals(1, dropped.get(), "evaluateBatch during drain must fail closed and increment drop metric")

                releaseFirst.complete(Unit)
                withTimeout(2_000) { drainJob.await() }

                dispatcher.evaluateBatch(sampleBatch(vehicleId = 3L))
                assertEquals(2, dropped.get(), "evaluateBatch after drain must fail closed and increment drop metric")
                assertEquals(listOf(1L), evaluatedBatches.toList())
            } finally {
                dispatcher.stop()
                scope.cancel()
            }
        }

    @Test
    fun `drainAndStop cancels stuck worker when timeout expires`() =
        runBlocking {
            val workerStarted = CompletableDeferred<Unit>()
            val workerCancelled = CompletableDeferred<Unit>()
            val stuckForever = CompletableDeferred<Unit>()
            val scope = ApplicationBackgroundScope()
            val dispatcher =
                AsyncProximityAlertDispatcher(
                    delegate =
                        object : ProximityAlertService {
                            override suspend fun evaluateBatch(batch: ProximityAlertBatch) {
                                workerStarted.complete(Unit)
                                try {
                                    stuckForever.await()
                                } catch (cancelled: CancellationException) {
                                    workerCancelled.complete(Unit)
                                    throw cancelled
                                }
                            }
                        },
                    backgroundScope = scope,
                )

            try {
                dispatcher.evaluateBatch(sampleBatch(vehicleId = 99L))
                withTimeout(2_000) { workerStarted.await() }

                withTimeout(2_000) {
                    dispatcher.drainAndStop(timeout = 50.milliseconds)
                }
                withTimeout(2_000) {
                    workerCancelled.await()
                }
            } finally {
                dispatcher.stop()
                scope.cancel()
            }
        }

    private fun droppedCountingMetrics(dropped: AtomicInteger): ProximityMetrics =
        object : ProximityMetrics {
            override fun recordProximityAlertEvaluation(elapsedNanos: Long) = Unit

            override fun recordProximityCandidateLookup(elapsedNanos: Long) = Unit

            override fun recordProximityCandidatePartition(elapsedNanos: Long) = Unit

            override fun recordProximityStateChunk(elapsedNanos: Long) = Unit

            override fun recordProximityNotificationDispatch(elapsedNanos: Long) = Unit

            override fun recordProximityAlertDropped() {
                dropped.incrementAndGet()
            }
        }

    private fun sampleBatch(vehicleId: Long): ProximityAlertBatch =
        ProximityAlertBatch(
            vehicleId = vehicleId,
            assignmentId = vehicleId * 10,
            companyId = 1L,
            latestReservedLocationSequence = 1L,
            points = listOf(ProximityAlertPoint(locationSequence = 1L, geoPoint = GeoPoint(47.4979, 19.0402))),
        )
}
