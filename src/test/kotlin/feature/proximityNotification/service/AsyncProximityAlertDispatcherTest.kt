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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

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

    private fun sampleBatch(vehicleId: Long): ProximityAlertBatch =
        ProximityAlertBatch(
            vehicleId = vehicleId,
            assignmentId = vehicleId * 10,
            companyId = 1L,
            latestReservedLocationSequence = 1L,
            points = listOf(ProximityAlertPoint(locationSequence = 1L, geoPoint = GeoPoint(47.4979, 19.0402))),
        )
}
