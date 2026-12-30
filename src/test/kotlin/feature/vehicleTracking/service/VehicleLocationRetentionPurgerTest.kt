/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.compliance.domain.ActiveLegalHoldState
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.ScopedLegalHolds
import com.mozgobolt.feature.vehicleTracking.domain.ClaimedOutboxBatch
import com.mozgobolt.feature.vehicleTracking.domain.PendingOutboxTimestamps
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationPartitionManager
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationRepository
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationStateSnapshot
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.fail
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.toJavaDuration

class VehicleLocationRetentionPurgerTest {
    @Test
    fun `nonpositive and infinite purge intervals or retention periods are rejected`() {
        val backgroundScope = ApplicationBackgroundScope()
        val repository = FakeVehicleLocationRepository()
        val outbox = FakeHistoryOutbox(Instant.EPOCH)
        try {
            fun purger(
                checkInterval: kotlin.time.Duration = 20.milliseconds,
                retentionPeriod: kotlin.time.Duration = LOCATION_RETENTION_PERIOD,
            ) = VehicleLocationRetentionPurger(
                repository = repository,
                outbox = outbox,
                tx = CountingTransactionalRunner(),
                backgroundScope = backgroundScope,
                checkInterval = checkInterval,
                retentionPeriod = retentionPeriod,
            )

            assertFailsWith<IllegalArgumentException> { purger(checkInterval = kotlin.time.Duration.ZERO) }
            assertFailsWith<IllegalArgumentException> {
                purger(checkInterval = kotlin.time.Duration.INFINITE)
            }
            assertFailsWith<IllegalArgumentException> {
                purger(retentionPeriod = kotlin.time.Duration.ZERO)
            }
            assertFailsWith<IllegalArgumentException> {
                purger(retentionPeriod = kotlin.time.Duration.INFINITE)
            }
        } finally {
            backgroundScope.cancel()
        }
    }

    private class CountingTransactionalRunner : TransactionalRunner {
        var callCount = 0
            private set

        override suspend fun <T> transactional(block: suspend () -> T): T {
            callCount++
            return block()
        }

        override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T =
            transactional { block().value }
    }

    private class FakeVehicleLocationRepository : VehicleLocationRepository {
        val purgeCutoffs = mutableListOf<Instant>()
        val excludedUsersOnPurge = mutableListOf<Set<Long>>()
        val excludedVehiclesOnPurge = mutableListOf<Set<Long>>()
        val excludedCompaniesOnPurge = mutableListOf<Set<Long>>()
        val excludedUsersOnErasure = mutableListOf<Set<Long>>()

        // Counts every attempt, including ones that go on to throw — mirrors
        // VehicleLocationHistoryOutboxWorkerTest's own reasoning for why this can't just be inferred from
        // purgeCutoffs alone once a throw is involved.
        var attemptCount = 0
            private set
        var throwOnNextPurge: Throwable? = null
        var deletedCountToReturn = 0
        val queuedErasureBatches = ArrayDeque<Int>()

        override suspend fun findLiveStateSnapshot(staleAfter: Duration): VehicleLocationStateSnapshot =
            error("not exercised by this test")

        override suspend fun insertAll(updates: List<VehicleLocationUpdate>) = error("not exercised by this test")

        override suspend fun insertAllForCurrentReferences(updates: List<VehicleLocationUpdate>): Int =
            error("not exercised by this test")

        override suspend fun purgeOlderThan(cutoff: Instant): Int {
            attemptCount++
            throwOnNextPurge?.let {
                throwOnNextPurge = null
                throw it
            }
            purgeCutoffs += cutoff
            return deletedCountToReturn
        }

        override suspend fun purgeOlderThanBatch(
            cutoff: Instant,
            limit: Int,
            excludeUserIds: Set<Long>,
            excludeVehicleIds: Set<Long>,
            excludeCompanyIds: Set<Long>,
        ): Int {
            excludedUsersOnPurge += excludeUserIds
            excludedVehiclesOnPurge += excludeVehicleIds
            excludedCompaniesOnPurge += excludeCompanyIds
            return purgeOlderThan(cutoff)
        }

        override suspend fun eraseNextQueuedUserLocationsBatch(batchLimit: Int): Int? =
            if (queuedErasureBatches.isEmpty()) null else queuedErasureBatches.removeFirst()

        override suspend fun eraseNextQueuedUserLocationsBatch(
            batchLimit: Int,
            excludeUserIds: Set<Long>,
        ): Int? {
            excludedUsersOnErasure += excludeUserIds
            return eraseNextQueuedUserLocationsBatch(batchLimit)
        }
    }

    private class FakeHistoryOutbox(
        private val databaseTime: Instant,
    ) : VehicleLocationHistoryOutboxRepository {
        val purgeCutoffs = mutableListOf<Instant>()
        val excludedUsersOnPurge = mutableListOf<Set<Long>>()
        val excludedVehiclesOnPurge = mutableListOf<Set<Long>>()
        val excludedCompaniesOnPurge = mutableListOf<Set<Long>>()
        var currentDatabaseTimeCalls = 0
            private set
        var deletedCountToReturn = 0

        override suspend fun currentDatabaseTime(): Instant {
            currentDatabaseTimeCalls++
            return databaseTime
        }

        override suspend fun enqueue(updates: List<VehicleLocationUpdate>) = error("not exercised by this test")

        override suspend fun claimBatch(
            now: Instant,
            limit: Int,
        ): ClaimedOutboxBatch = error("not exercised by this test")

        override suspend fun deleteProcessed(ids: Collection<Long>): Int = error("not exercised by this test")

        override suspend fun scheduleRetry(
            ids: Collection<Long>,
            nextAttemptAt: Instant,
            failureType: String,
        ): Int = error("not exercised by this test")

        override suspend fun markFailed(
            id: Long,
            failedAt: Instant,
            failureType: String,
        ): Boolean = error("not exercised by this test")

        override suspend fun purgeOlderThan(cutoff: Instant): Int {
            purgeCutoffs += cutoff
            return deletedCountToReturn
        }

        override suspend fun purgeOlderThanBatch(
            cutoff: Instant,
            limit: Int,
            excludeUserIds: Set<Long>,
            excludeVehicleIds: Set<Long>,
            excludeCompanyIds: Set<Long>,
        ): Int {
            excludedUsersOnPurge += excludeUserIds
            excludedVehiclesOnPurge += excludeVehicleIds
            excludedCompaniesOnPurge += excludeCompanyIds
            return purgeOlderThan(cutoff)
        }

        override suspend fun findOldestPendingTimestamps(): PendingOutboxTimestamps? = null
    }

    private suspend fun pollUntil(
        timeoutMs: Long = 3000,
        intervalMs: Long = 15,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            delay(intervalMs)
        }
        fail("condition not met within ${timeoutMs}ms")
    }

    @Test
    fun `purge deletes staged and persisted points using one database-clock cutoff in one transaction`() =
        runBlocking {
            val repository = FakeVehicleLocationRepository()
            val databaseTime = Instant.parse("2026-01-31T12:00:00Z")
            val outbox = FakeHistoryOutbox(databaseTime)
            val tx = CountingTransactionalRunner()
            val expectedCutoff = databaseTime.minus(LOCATION_RETENTION_PERIOD.toJavaDuration())
            repository.deletedCountToReturn = 3
            outbox.deletedCountToReturn = 2
            val purger =
                VehicleLocationRetentionPurger(
                    repository = repository,
                    outbox = outbox,
                    tx = tx,
                    backgroundScope = ApplicationBackgroundScope(),
                )

            assertEquals(5, purger.purge())

            assertEquals(1, tx.callCount)
            assertEquals(listOf(expectedCutoff), repository.purgeCutoffs)
            assertEquals(listOf(expectedCutoff), outbox.purgeCutoffs)
            assertEquals(1, outbox.currentDatabaseTimeCalls)
        }

    @Test
    fun `REGRESSION a failed purge does not permanently kill the periodic loop`() =
        runBlocking {
            // Same shape as VehicleLocationHistoryOutboxWorkerTest's regression test: an exception
            // escaping purge() inside the start() loop must not terminate the whole background
            // job, or every future interval's purge would silently stop firing until restart.
            val repository = FakeVehicleLocationRepository()
            val outbox = FakeHistoryOutbox(Instant.EPOCH)
            val purger =
                VehicleLocationRetentionPurger(
                    repository = repository,
                    outbox = outbox,
                    tx = CountingTransactionalRunner(),
                    backgroundScope = ApplicationBackgroundScope(),
                    checkInterval = 20.milliseconds,
                )
            repository.throwOnNextPurge = IOException("simulated transient DB failure")

            try {
                purger.start()
                pollUntil { repository.attemptCount >= 1 }

                pollUntil { repository.purgeCutoffs.isNotEmpty() }
            } finally {
                purger.stop()
            }
        }

    @Test
    fun `stop halts future automatic purges`() =
        runBlocking {
            val repository = FakeVehicleLocationRepository()
            val outbox = FakeHistoryOutbox(Instant.EPOCH)
            val purger =
                VehicleLocationRetentionPurger(
                    repository = repository,
                    outbox = outbox,
                    tx = CountingTransactionalRunner(),
                    backgroundScope = ApplicationBackgroundScope(),
                    checkInterval = 20.milliseconds,
                )
            purger.start()
            pollUntil { repository.attemptCount >= 1 }

            purger.stop()
            val countAtStop = repository.attemptCount
            delay(150) // well more than one checkInterval — enough for a still-running loop to (wrongly) fire again

            assertEquals(countAtStop, repository.attemptCount, "stop() must prevent any further automatic purge")
        }

    @Test
    fun `start provisions upcoming partitions on startup and purge drops expired partitions outside tx`() =
        runBlocking {
            val repository = FakeVehicleLocationRepository()
            val databaseTime = Instant.parse("2026-03-15T12:00:00Z")
            val outbox = FakeHistoryOutbox(databaseTime)
            val tx = CountingTransactionalRunner()
            val ensureAnchors = mutableListOf<Instant?>()
            val dropCutoffs = mutableListOf<Instant>()
            val partitionManager =
                object : VehicleLocationPartitionManager {
                    override suspend fun ensurePartitions(anchor: Instant?): Int {
                        ensureAnchors += anchor
                        return 1
                    }

                    override suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String> {
                        dropCutoffs += retentionCutoff
                        return listOf("vehicle_locations_p_20260105")
                    }
                }
            val backgroundScope = ApplicationBackgroundScope()
            val purger =
                VehicleLocationRetentionPurger(
                    repository = repository,
                    outbox = outbox,
                    tx = tx,
                    backgroundScope = backgroundScope,
                    checkInterval = 20.milliseconds,
                    partitionManager = partitionManager,
                )

            try {
                purger.start()
                pollUntil { ensureAnchors.isNotEmpty() && dropCutoffs.isNotEmpty() }
            } finally {
                purger.stop()
                backgroundScope.cancel()
            }

            val expectedPartitionCutoff = databaseTime.minus(PARTITION_RETENTION_PERIOD.toJavaDuration())
            assertEquals(null, ensureAnchors.first())
            assertEquals(expectedPartitionCutoff, dropCutoffs.first())
        }

    @Test
    fun `drainUserErasureQueue drains all queued batches in separate transactions until empty`() =
        runBlocking {
            val repository = FakeVehicleLocationRepository()
            repository.queuedErasureBatches.addAll(listOf(1_000, 250))
            val outbox = FakeHistoryOutbox(Instant.EPOCH)
            val tx = CountingTransactionalRunner()
            val backgroundScope = ApplicationBackgroundScope()
            val purger =
                VehicleLocationRetentionPurger(
                    repository = repository,
                    outbox = outbox,
                    tx = tx,
                    backgroundScope = backgroundScope,
                )

            try {
                assertEquals(1_250, purger.drainUserErasureQueue())
                // Two non-null batches + one trailing null check = 3 transactions.
                assertEquals(3, tx.callCount)
            } finally {
                backgroundScope.cancel()
            }
        }

    @Test
    fun `default retention periods are 72h operational GPS TTL and 7d partition grace`() {
        assertEquals(72.hours, LOCATION_RETENTION_PERIOD)
        assertEquals(72.hours + 7.days, PARTITION_RETENTION_PERIOD)
    }

    @Test
    fun `active legal hold skips held users on purge and erasure and defers partition drops`() =
        runBlocking {
            val repository = FakeVehicleLocationRepository()
            repository.deletedCountToReturn = 2
            repository.queuedErasureBatches.add(4)
            val databaseTime = Instant.parse("2026-03-15T12:00:00Z")
            val outbox = FakeHistoryOutbox(databaseTime)
            outbox.deletedCountToReturn = 1
            val dropCutoffs = mutableListOf<Instant>()
            val partitionManager =
                object : VehicleLocationPartitionManager {
                    override suspend fun ensurePartitions(anchor: Instant?): Int = 0

                    override suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String> {
                        dropCutoffs += retentionCutoff
                        return listOf("vehicle_locations_p_20260105")
                    }
                }
            val heldUsers = setOf(42L, 99L)
            val legalHoldChecker =
                object : LegalHoldChecker {
                    override suspend fun hasActiveHoldForUser(userId: Long): Boolean = userId in heldUsers

                    override suspend fun findActiveHeldUserIds(): Set<Long> = heldUsers

                    override suspend fun hasAnyActiveHold(): Boolean = true

                    override suspend fun hasGlobalActiveHold(): Boolean = false
                }
            val backgroundScope = ApplicationBackgroundScope()
            val purger =
                VehicleLocationRetentionPurger(
                    repository = repository,
                    outbox = outbox,
                    tx = CountingTransactionalRunner(),
                    backgroundScope = backgroundScope,
                    partitionManager = partitionManager,
                    legalHoldChecker = legalHoldChecker,
                )

            try {
                assertEquals(3, purger.purge())
                assertEquals(listOf(heldUsers), repository.excludedUsersOnPurge)
                assertEquals(listOf(heldUsers), outbox.excludedUsersOnPurge)
                assertEquals(listOf(heldUsers, heldUsers), repository.excludedUsersOnErasure)
                assertEquals(emptyList(), dropCutoffs)
            } finally {
                backgroundScope.cancel()
            }
        }

    @Test
    fun `active vehicle and company legal holds are forwarded on purge`() =
        runBlocking {
            val repository = FakeVehicleLocationRepository()
            repository.deletedCountToReturn = 1
            val outbox = FakeHistoryOutbox(Instant.parse("2026-03-15T12:00:00Z"))
            val heldVehicles = setOf(77L)
            val heldCompanies = setOf(88L)
            val legalHoldChecker =
                object : LegalHoldChecker {
                    override suspend fun hasActiveHoldForUser(userId: Long): Boolean = false

                    override suspend fun hasActiveHoldForCompany(companyId: Long): Boolean = companyId in heldCompanies

                    override suspend fun hasActiveHoldForVehicle(vehicleId: Long): Boolean = vehicleId in heldVehicles

                    override suspend fun findActiveHeldUserIds(): Set<Long> = emptySet()

                    override suspend fun findActiveHeldCompanyIds(): Set<Long> = heldCompanies

                    override suspend fun findActiveHeldVehicleIds(): Set<Long> = heldVehicles

                    override suspend fun hasAnyActiveHold(): Boolean = true

                    override suspend fun hasGlobalActiveHold(): Boolean = false
                }
            val backgroundScope = ApplicationBackgroundScope()
            val purger =
                VehicleLocationRetentionPurger(
                    repository = repository,
                    outbox = outbox,
                    tx = CountingTransactionalRunner(),
                    backgroundScope = backgroundScope,
                    legalHoldChecker = legalHoldChecker,
                )

            try {
                assertEquals(1, purger.purge())
                assertEquals(listOf(heldVehicles), repository.excludedVehiclesOnPurge)
                assertEquals(listOf(heldCompanies), repository.excludedCompaniesOnPurge)
                assertEquals(listOf(heldVehicles), outbox.excludedVehiclesOnPurge)
                assertEquals(listOf(heldCompanies), outbox.excludedCompaniesOnPurge)
            } finally {
                backgroundScope.cancel()
            }
        }

    @Test
    fun `scoped holds forward ScopedLegalHolds to partitionManager instead of deferring all partition drops`() =
        runBlocking {
            val repository = FakeVehicleLocationRepository()
            val databaseTime = Instant.parse("2026-03-15T12:00:00Z")
            val outbox = FakeHistoryOutbox(databaseTime)
            val scopedDropCalls = mutableListOf<Pair<Instant, ScopedLegalHolds>>()
            val unscopedDropCalls = mutableListOf<Instant>()
            val partitionManager =
                object : VehicleLocationPartitionManager {
                    override suspend fun ensurePartitions(anchor: Instant?): Int = 0

                    override suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String> {
                        unscopedDropCalls += retentionCutoff
                        return emptyList()
                    }

                    override suspend fun dropExpiredPartitions(
                        retentionCutoff: Instant,
                        holdScope: ScopedLegalHolds,
                    ): List<String> {
                        scopedDropCalls += retentionCutoff to holdScope
                        return listOf("vehicle_locations_p_20260105")
                    }
                }
            val expectedScope =
                ScopedLegalHolds(
                    userIds = setOf(11L),
                    companyIds = setOf(22L),
                    vehicleIds = setOf(33L),
                )
            val legalHoldChecker =
                object : LegalHoldChecker {
                    override suspend fun hasActiveHoldForUser(userId: Long): Boolean = userId in expectedScope.userIds

                    override suspend fun findActiveHeldUserIds(): Set<Long> = expectedScope.userIds

                    override suspend fun findActiveHeldCompanyIds(): Set<Long> = expectedScope.companyIds

                    override suspend fun findActiveHeldVehicleIds(): Set<Long> = expectedScope.vehicleIds

                    override suspend fun hasAnyActiveHold(): Boolean = true

                    override suspend fun hasGlobalActiveHold(): Boolean = false
                }
            val backgroundScope = ApplicationBackgroundScope()
            val purger =
                VehicleLocationRetentionPurger(
                    repository = repository,
                    outbox = outbox,
                    tx = CountingTransactionalRunner(),
                    backgroundScope = backgroundScope,
                    partitionManager = partitionManager,
                    legalHoldChecker = legalHoldChecker,
                )

            try {
                purger.purge()
                val expectedCutoff = databaseTime.minus(PARTITION_RETENTION_PERIOD.toJavaDuration())
                assertEquals(emptyList(), unscopedDropCalls)
                assertEquals(listOf(expectedCutoff to expectedScope), scopedDropCalls)
            } finally {
                backgroundScope.cancel()
            }
        }

    @Test
    fun `partition drop reads a single ActiveLegalHoldState snapshot without calling hasGlobalActiveHold`() =
        runBlocking {
            val repository = FakeVehicleLocationRepository()
            val databaseTime = Instant.parse("2026-03-15T12:00:00Z")
            val outbox = FakeHistoryOutbox(databaseTime)
            val scopedDropCalls = mutableListOf<Pair<Instant, ScopedLegalHolds>>()
            val partitionManager =
                object : VehicleLocationPartitionManager {
                    override suspend fun ensurePartitions(anchor: Instant?): Int = 0

                    override suspend fun dropExpiredPartitions(retentionCutoff: Instant): List<String> = emptyList()

                    override suspend fun dropExpiredPartitions(
                        retentionCutoff: Instant,
                        holdScope: ScopedLegalHolds,
                    ): List<String> {
                        scopedDropCalls += retentionCutoff to holdScope
                        return listOf("vehicle_locations_p_20260105")
                    }
                }
            var stateCalls = 0
            var globalCalls = 0
            var scopeCalls = 0
            var nextState: ActiveLegalHoldState = ActiveLegalHoldState.Global
            val legalHoldChecker =
                object : LegalHoldChecker {
                    override suspend fun hasActiveHoldForUser(userId: Long): Boolean = false

                    override suspend fun findActiveHeldUserIds(): Set<Long> = emptySet()

                    override suspend fun findActiveHoldScope(): ScopedLegalHolds {
                        scopeCalls++
                        return ScopedLegalHolds()
                    }

                    override suspend fun hasAnyActiveHold(): Boolean = true

                    override suspend fun hasGlobalActiveHold(): Boolean {
                        globalCalls++
                        return false
                    }

                    override suspend fun findActiveHoldState(): ActiveLegalHoldState {
                        stateCalls++
                        return nextState
                    }
                }
            val backgroundScope = ApplicationBackgroundScope()
            val purger =
                VehicleLocationRetentionPurger(
                    repository = repository,
                    outbox = outbox,
                    tx = CountingTransactionalRunner(),
                    backgroundScope = backgroundScope,
                    partitionManager = partitionManager,
                    legalHoldChecker = legalHoldChecker,
                )

            try {
                purger.purge()
                assertEquals(1, stateCalls)
                assertEquals(0, globalCalls)
                assertEquals(0, scopeCalls)
                assertEquals(emptyList(), scopedDropCalls)

                val snapshotScope = ScopedLegalHolds(userIds = setOf(15L), vehicleIds = setOf(25L))
                nextState = ActiveLegalHoldState.Scoped(snapshotScope)
                purger.purge()
                val expectedCutoff = databaseTime.minus(PARTITION_RETENTION_PERIOD.toJavaDuration())
                assertEquals(3, stateCalls)
                assertEquals(0, globalCalls)
                assertEquals(0, scopeCalls)
                assertEquals(listOf(expectedCutoff to snapshotScope), scopedDropCalls)
            } finally {
                backgroundScope.cancel()
            }
        }
}
