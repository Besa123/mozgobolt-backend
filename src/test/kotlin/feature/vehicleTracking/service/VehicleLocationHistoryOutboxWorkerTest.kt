/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.vehicleTracking.domain.ClaimedOutboxBatch
import com.mozgobolt.feature.vehicleTracking.domain.PendingOutboxTimestamps
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxPoint
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationPartitionManager
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationRepository
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationStateSnapshot
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class VehicleLocationHistoryOutboxWorkerTest {
    private data class PendingPoint(
        val id: Long,
        val update: VehicleLocationUpdate,
        val attemptCount: Int,
        val nextAttemptAt: Instant,
        val failed: Boolean = false,
    )

    private class FakeHistoryOutbox : VehicleLocationHistoryOutboxRepository {
        private val lock = Any()
        private val pending = mutableListOf<PendingPoint>()
        private var nextId = 1L
        var nextQuarantinedCount = 0

        override suspend fun currentDatabaseTime(): Instant = Instant.now()

        override suspend fun enqueue(updates: List<VehicleLocationUpdate>) {
            val now = Instant.now()
            synchronized(lock) {
                updates.forEach { update ->
                    pending +=
                        PendingPoint(
                            id = nextId++,
                            update = update,
                            attemptCount = 0,
                            nextAttemptAt = now,
                        )
                }
            }
        }

        override suspend fun claimBatch(
            now: Instant,
            limit: Int,
        ): ClaimedOutboxBatch =
            synchronized(lock) {
                val quarantined = nextQuarantinedCount.also { nextQuarantinedCount = 0 }
                val points =
                    pending
                        .asSequence()
                        .filter { !it.failed && it.nextAttemptAt <= now }
                        .take(limit)
                        .map { VehicleLocationHistoryOutboxPoint(it.id, it.update, it.attemptCount) }
                        .toList()
                ClaimedOutboxBatch(points = points, quarantinedCount = quarantined)
            }

        override suspend fun claimByIds(
            ids: Collection<Long>,
            now: Instant,
        ): List<VehicleLocationHistoryOutboxPoint> =
            synchronized(lock) {
                val idSet = ids.toSet()
                pending
                    .asSequence()
                    .filter { !it.failed && it.nextAttemptAt <= now && it.id in idSet }
                    .map { VehicleLocationHistoryOutboxPoint(it.id, it.update, it.attemptCount) }
                    .toList()
            }

        override suspend fun deleteProcessed(ids: Collection<Long>): Int =
            synchronized(lock) {
                val idSet = ids.toSet()
                val before = pending.size
                pending.removeAll { it.id in idSet }
                before - pending.size
            }

        override suspend fun scheduleRetry(
            ids: Collection<Long>,
            nextAttemptAt: Instant,
            failureType: String,
        ): Int =
            synchronized(lock) {
                val idSet = ids.toSet()
                val matching = pending.withIndex().filter { it.value.id in idSet }
                matching.forEach { (index, point) ->
                    pending[index] =
                        point.copy(
                            attemptCount = point.attemptCount + 1,
                            nextAttemptAt = nextAttemptAt,
                        )
                }
                matching.size
            }

        override suspend fun markFailed(
            id: Long,
            failedAt: Instant,
            failureType: String,
        ): Boolean =
            synchronized(lock) {
                val index = pending.indexOfFirst { it.id == id }
                if (index < 0) {
                    false
                } else {
                    pending[index] = pending[index].copy(failed = true)
                    true
                }
            }

        override suspend fun purgeOlderThan(cutoff: Instant): Int = error("not exercised by this test")

        override suspend fun findOldestPendingTimestamps(): PendingOutboxTimestamps? =
            synchronized(lock) {
                val active = pending.filter { !it.failed }
                if (active.isEmpty()) {
                    null
                } else {
                    PendingOutboxTimestamps(
                        oldestCreatedAt = active.minOf { it.nextAttemptAt },
                        oldestRecordedAt = active.minOf { it.update.recordedAt },
                    )
                }
            }

        fun pendingCount(): Int = synchronized(lock) { pending.size }

        fun failedCount(): Int = synchronized(lock) { pending.count { it.failed } }

        fun resetRetryScheduleForTest() =
            synchronized(lock) {
                for (index in pending.indices) {
                    pending[index] = pending[index].copy(nextAttemptAt = Instant.EPOCH)
                }
            }
    }

    private class FlakyLocationRepository : VehicleLocationRepository {
        private val attemptCounter = AtomicInteger()
        val attempts: Int get() = attemptCounter.get()
        val persisted = CopyOnWriteArrayList<VehicleLocationUpdate>()

        override suspend fun findLiveStateSnapshot(staleAfter: Duration): VehicleLocationStateSnapshot =
            error("not exercised by this test")

        override suspend fun insertAll(updates: List<VehicleLocationUpdate>) = error("not exercised by this test")

        override suspend fun insertAllForCurrentReferences(updates: List<VehicleLocationUpdate>): Int {
            if (attemptCounter.incrementAndGet() == 1) {
                throw SQLException("temporary connection failure", "08006")
            }
            persisted += updates
            return 0
        }

        override suspend fun purgeOlderThan(cutoff: Instant): Int = error("not exercised by this test")
    }

    private class ImmediateTransactionalRunner : TransactionalRunner {
        val savepointsPerTransaction = mutableListOf<Int>()
        private var currentTxSavepoints = 0

        override suspend fun <T> transactional(block: suspend () -> T): T {
            currentTxSavepoints = 0
            return try {
                block()
            } finally {
                savepointsPerTransaction += currentTxSavepoints
            }
        }

        override suspend fun <T> savepoint(block: suspend () -> T): T {
            currentTxSavepoints++
            return block()
        }

        override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T =
            transactional { block().value }
    }

    @Test
    fun `background worker retries transient database failures without losing staged points`() =
        runBlocking {
            val outbox = FakeHistoryOutbox()
            val repository = FlakyLocationRepository()
            val backgroundScope = ApplicationBackgroundScope()
            val registry = SimpleMeterRegistry()
            val worker =
                VehicleLocationHistoryOutboxWorker(
                    outbox = outbox,
                    repository = repository,
                    tx = ImmediateTransactionalRunner(),
                    backgroundScope = backgroundScope,
                    pollInterval = 10.milliseconds,
                    batchSize = 10,
                    metrics = MicrometerVehicleTrackingMetrics(registry),
                )
            val update = update(vehicleId = 7)
            outbox.enqueue(listOf(update))

            try {
                worker.start()
                withTimeout(3.seconds) {
                    while (repository.persisted.isEmpty() || outbox.pendingCount() != 0) delay(10)
                }

                assertEquals(listOf(update), repository.persisted)
                assertEquals(2, repository.attempts)
                assertEquals(0, outbox.pendingCount())
                assertEquals(
                    1.0,
                    registry.get("mozgobolt.vehicle_tracking.telemetry.history.batch.retries").counter().count(),
                )
            } finally {
                worker.stop()
                backgroundScope.cancel()
                registry.close()
            }
        }

    @Test
    fun `missing partition 23514 schedules retry and provisions partition instead of dead-lettering`() =
        runBlocking {
            val outbox = FakeHistoryOutbox()
            val ensuredAnchors = CopyOnWriteArrayList<Instant?>()
            val partitionReady = AtomicInteger(0)
            val persisted = CopyOnWriteArrayList<VehicleLocationUpdate>()
            val repository =
                object : VehicleLocationRepository {
                    override suspend fun findLiveStateSnapshot(staleAfter: Duration): VehicleLocationStateSnapshot =
                        error("not exercised")

                    override suspend fun insertAll(updates: List<VehicleLocationUpdate>) = error("not exercised")

                    override suspend fun insertAllForCurrentReferences(updates: List<VehicleLocationUpdate>): Int {
                        if (partitionReady.get() == 0) {
                            throw SQLException(
                                "ERROR: no partition of relation \"vehicle_locations\" found for row",
                                "23514",
                            )
                        }
                        persisted += updates
                        return 0
                    }

                    override suspend fun purgeOlderThan(cutoff: Instant): Int = error("not exercised")
                }
            val partitionManager =
                object : VehicleLocationPartitionManager {
                    override suspend fun ensurePartitions(anchor: Instant?): Int {
                        ensuredAnchors += anchor
                        partitionReady.set(1)
                        return 1
                    }

                    override suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String> = emptyList()
                }
            val backgroundScope = ApplicationBackgroundScope()
            val futureTime = Instant.parse("2028-06-15T10:00:00Z")
            val sameWeekLater = Instant.parse("2028-06-16T18:30:00Z")
            val expectedWeekStart = Instant.parse("2028-06-12T00:00:00Z")
            val point1 = update(vehicleId = 9L, receivedAt = futureTime)
            val point2 = update(vehicleId = 10L, receivedAt = sameWeekLater)
            outbox.enqueue(listOf(point1, point2))
            val worker =
                VehicleLocationHistoryOutboxWorker(
                    outbox = outbox,
                    repository = repository,
                    tx = ImmediateTransactionalRunner(),
                    backgroundScope = backgroundScope,
                    partitionManager = partitionManager,
                )

            try {
                assertEquals(2, worker.processBatchOnce())
                assertEquals(0, outbox.failedCount(), "missing partition 23514 must not dead-letter outbox rows")
                assertEquals(2, outbox.pendingCount())
                assertEquals(listOf<Instant?>(expectedWeekStart), ensuredAnchors.toList())

                outbox.resetRetryScheduleForTest()
                assertEquals(2, worker.processBatchOnce())
                assertEquals(0, outbox.pendingCount())
                assertEquals(listOf(point1, point2), persisted.toList())
            } finally {
                backgroundScope.cancel()
            }
        }

    @Test
    fun `outbox worker updates processing-time and event-time lag gauges and resets to zero when drained`() =
        runBlocking {
            val now = Instant.parse("2026-06-01T12:00:00Z")
            val createdAt = now.minusSeconds(12)
            val recordedAt = now.minusSeconds(45)
            val outbox =
                object : VehicleLocationHistoryOutboxRepository {
                    var hasPending = true

                    override suspend fun currentDatabaseTime(): Instant = now

                    override suspend fun enqueue(updates: List<VehicleLocationUpdate>) = Unit

                    override suspend fun claimBatch(
                        now: Instant,
                        limit: Int,
                    ): ClaimedOutboxBatch =
                        ClaimedOutboxBatch(
                            points =
                                if (hasPending) {
                                    listOf(
                                        VehicleLocationHistoryOutboxPoint(
                                            id = 1L,
                                            update =
                                                VehicleLocationUpdate(
                                                    vehicleId = 1L,
                                                    vendorUserId = 1L,
                                                    latitude = 0.0,
                                                    longitude = 0.0,
                                                    recordedAt = recordedAt,
                                                    receivedAt = createdAt,
                                                    cellId = CellId("test-cell"),
                                                    locationSequence = 1,
                                                ),
                                            attemptCount = 0,
                                        ),
                                    )
                                } else {
                                    emptyList()
                                },
                        )

                    override suspend fun deleteProcessed(ids: Collection<Long>): Int = ids.size

                    override suspend fun scheduleRetry(
                        ids: Collection<Long>,
                        nextAttemptAt: Instant,
                        failureType: String,
                    ): Int = 0

                    override suspend fun markFailed(
                        id: Long,
                        failedAt: Instant,
                        failureType: String,
                    ): Boolean = false

                    override suspend fun purgeOlderThan(cutoff: Instant): Int = 0

                    override suspend fun findOldestPendingTimestamps(): PendingOutboxTimestamps? =
                        if (hasPending) {
                            PendingOutboxTimestamps(oldestCreatedAt = createdAt, oldestRecordedAt = recordedAt)
                        } else {
                            null
                        }
                }
            val repository =
                object : VehicleLocationRepository {
                    override suspend fun findLiveStateSnapshot(staleAfter: Duration): VehicleLocationStateSnapshot =
                        error("not exercised")

                    override suspend fun insertAll(updates: List<VehicleLocationUpdate>) = error("not exercised")

                    override suspend fun insertAllForCurrentReferences(updates: List<VehicleLocationUpdate>): Int = 0

                    override suspend fun purgeOlderThan(cutoff: Instant): Int = 0
                }
            val registry = SimpleMeterRegistry()
            val metrics = MicrometerVehicleTrackingMetrics(registry)
            val backgroundScope = ApplicationBackgroundScope()
            val worker =
                VehicleLocationHistoryOutboxWorker(
                    outbox = outbox,
                    repository = repository,
                    tx = ImmediateTransactionalRunner(),
                    backgroundScope = backgroundScope,
                    metrics = metrics,
                    lagSampleInterval = kotlin.time.Duration.ZERO,
                )

            try {
                assertEquals(1, worker.processBatchOnce())
                val processingLag =
                    registry.get("mozgobolt.vehicle_tracking.history.outbox.processing.lag.seconds").gauge()
                val eventTimeLag =
                    registry.get("mozgobolt.vehicle_tracking.history.outbox.event.time.lag.seconds").gauge()
                assertEquals(12.0, processingLag.value())
                assertEquals(45.0, eventTimeLag.value())

                outbox.hasPending = false
                assertEquals(null, worker.processBatchOnce())
                assertEquals(0.0, processingLag.value())
                assertEquals(0.0, eventTimeLag.value())
            } finally {
                backgroundScope.cancel()
            }
        }

    @Test
    fun `poisoned batch caps savepoints per tx and resolves remaining points in micro-transactions`() =
        runBlocking {
            val outbox = FakeHistoryOutbox()
            val poisonedSequences = (1L..64L).filter { it % 2L == 0L || it <= 8L }.toSet()
            val persistedSequences = CopyOnWriteArrayList<Long>()
            val repository =
                object : VehicleLocationRepository {
                    override suspend fun findLiveStateSnapshot(staleAfter: Duration): VehicleLocationStateSnapshot =
                        error("not exercised")

                    override suspend fun insertAll(updates: List<VehicleLocationUpdate>) = error("not exercised")

                    override suspend fun insertAllForCurrentReferences(updates: List<VehicleLocationUpdate>): Int {
                        if (updates.any { it.locationSequence in poisonedSequences }) {
                            throw SQLException("simulated constraint violation", "23514")
                        }
                        persistedSequences.addAll(updates.map(VehicleLocationUpdate::locationSequence))
                        return 0
                    }

                    override suspend fun purgeOlderThan(cutoff: Instant): Int = 0
                }
            val updates =
                (1L..64L).map { seq ->
                    VehicleLocationUpdate(
                        vehicleId = 7L,
                        vendorUserId = 1L,
                        latitude = 47.4979,
                        longitude = 19.0402,
                        recordedAt = Instant.EPOCH.plusSeconds(seq),
                        receivedAt = Instant.EPOCH.plusSeconds(seq),
                        cellId = CellId("test-cell"),
                        locationSequence = seq,
                    )
                }
            outbox.enqueue(updates)
            val tx = ImmediateTransactionalRunner()
            val backgroundScope = ApplicationBackgroundScope()
            val worker =
                VehicleLocationHistoryOutboxWorker(
                    outbox = outbox,
                    repository = repository,
                    tx = tx,
                    backgroundScope = backgroundScope,
                    batchSize = 64,
                )

            try {
                assertEquals(64, worker.processBatchOnce())
                val maxSavepoints = tx.savepointsPerTransaction.maxOrNull() ?: 0
                assertTrue(
                    maxSavepoints <= MAX_SAVEPOINTS_PER_TRANSACTION,
                    "Expected <= $MAX_SAVEPOINTS_PER_TRANSACTION savepoints per TX, got ${tx.savepointsPerTransaction}",
                )
                assertTrue(
                    tx.savepointsPerTransaction.size > 2,
                    "Expected micro-transaction fallback to split poisoned batch across multiple TXs",
                )
                assertEquals(poisonedSequences.size, outbox.failedCount())
                assertEquals(poisonedSequences.size, outbox.pendingCount())
                assertEquals(
                    (1L..64L).filterNot { it in poisonedSequences },
                    persistedSequences.sorted(),
                )
            } finally {
                backgroundScope.cancel()
            }
        }

    @Test
    fun `transient database errors dead-letter outbox points after MAX_HISTORY_OUTBOX_ATTEMPTS`() =
        runBlocking {
            val outbox = FakeHistoryOutbox()
            val repository =
                object : VehicleLocationRepository {
                    override suspend fun findLiveStateSnapshot(staleAfter: Duration): VehicleLocationStateSnapshot =
                        error("not exercised")

                    override suspend fun insertAll(updates: List<VehicleLocationUpdate>) = error("not exercised")

                    override suspend fun insertAllForCurrentReferences(updates: List<VehicleLocationUpdate>): Int =
                        throw SQLException("transient connection drop", "08006")

                    override suspend fun purgeOlderThan(cutoff: Instant): Int = 0
                }
            val backgroundScope = ApplicationBackgroundScope()
            val worker =
                VehicleLocationHistoryOutboxWorker(
                    outbox = outbox,
                    repository = repository,
                    tx = ImmediateTransactionalRunner(),
                    backgroundScope = backgroundScope,
                    batchSize = 10,
                )
            outbox.enqueue(listOf(update(vehicleId = 7)))

            try {
                repeat(MAX_HISTORY_OUTBOX_ATTEMPTS - 1) { attemptIndex ->
                    assertEquals(1, worker.processBatchOnce(), "attempt ${attemptIndex + 1} should claim")
                    assertEquals(
                        0,
                        outbox.failedCount(),
                        "must not dead-letter before attempt $MAX_HISTORY_OUTBOX_ATTEMPTS",
                    )
                    outbox.resetRetryScheduleForTest()
                }
                assertEquals(1, worker.processBatchOnce())
                assertEquals(
                    1,
                    outbox.failedCount(),
                    "point must be dead-lettered once it reaches MAX_HISTORY_OUTBOX_ATTEMPTS",
                )
                assertEquals(null, worker.processBatchOnce())
            } finally {
                backgroundScope.cancel()
            }
        }

    @Test
    fun `quarantined poison-pill rows increment failed metric and return non-null to skip idle sleep`() =
        runBlocking {
            val outbox = FakeHistoryOutbox()
            outbox.nextQuarantinedCount = 2
            val registry = SimpleMeterRegistry()
            val repository =
                object : VehicleLocationRepository {
                    override suspend fun findLiveStateSnapshot(staleAfter: Duration): VehicleLocationStateSnapshot =
                        error("not exercised")

                    override suspend fun insertAll(updates: List<VehicleLocationUpdate>) = error("not exercised")

                    override suspend fun insertAllForCurrentReferences(updates: List<VehicleLocationUpdate>): Int = 0

                    override suspend fun purgeOlderThan(cutoff: Instant): Int = 0
                }
            val backgroundScope = ApplicationBackgroundScope()
            val worker =
                VehicleLocationHistoryOutboxWorker(
                    outbox = outbox,
                    repository = repository,
                    tx = ImmediateTransactionalRunner(),
                    backgroundScope = backgroundScope,
                    metrics = MicrometerVehicleTrackingMetrics(registry),
                )

            try {
                assertEquals(
                    0,
                    worker.processBatchOnce(),
                    "quarantined batch must return non-null count so polling loop continues without 250ms idle sleep",
                )
                assertEquals(
                    2.0,
                    registry.get("mozgobolt.vehicle_tracking.telemetry.history.outbox.points.failed").counter().count(),
                )
                assertEquals(null, worker.processBatchOnce())
            } finally {
                backgroundScope.cancel()
                registry.close()
            }
        }

    private fun update(
        vehicleId: Long,
        receivedAt: Instant = Instant.EPOCH,
    ) = VehicleLocationUpdate(
        vehicleId = vehicleId,
        vendorUserId = vehicleId,
        latitude = 0.0,
        longitude = 0.0,
        recordedAt = Instant.EPOCH,
        receivedAt = receivedAt,
        cellId = CellId("test-cell"),
        locationSequence = 1,
    )
}
