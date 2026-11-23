/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehiclePing.service

import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingRepository
import com.mozgobolt.feature.vehiclePing.domain.model.VehiclePing
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

class VehiclePingRetentionPurgerTest {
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

    private class FakeVehiclePingRepository(
        var databaseNow: Instant = Instant.now(),
    ) : VehiclePingRepository {
        val cutoffs = mutableListOf<Instant>()
        var attemptCount = 0
            private set
        var throwOnNextPurge: Throwable? = null
        var deletedCount = 0

        override suspend fun currentDatabaseTime(): Instant = databaseNow

        override suspend fun lastSentAt(
            vehicleId: Long,
            buyerUserId: Long,
        ): Instant? = error("not exercised by this test")

        override suspend fun recordLatest(
            vehicleId: Long,
            buyerUserId: Long,
            sentAt: Instant,
        ): VehiclePing = error("not exercised by this test")

        override suspend fun purgeOlderThan(cutoff: Instant): Int {
            attemptCount++
            throwOnNextPurge?.let {
                throwOnNextPurge = null
                throw it
            }
            cutoffs += cutoff
            return deletedCount
        }
    }

    private suspend fun pollUntil(
        timeoutMs: Long = 3_000,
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
    fun `nonpositive and infinite purge intervals or retention periods are rejected`() {
        val scope = ApplicationBackgroundScope()
        try {
            fun purger(
                checkInterval: Duration = 20.milliseconds,
                retentionPeriod: Duration = PING_COOLDOWN,
            ) = VehiclePingRetentionPurger(
                repository = FakeVehiclePingRepository(),
                tx = CountingTransactionalRunner(),
                backgroundScope = scope,
                checkInterval = checkInterval,
                retentionPeriod = retentionPeriod,
            )

            assertFailsWith<IllegalArgumentException> { purger(checkInterval = Duration.ZERO) }
            assertFailsWith<IllegalArgumentException> { purger(checkInterval = Duration.INFINITE) }
            assertFailsWith<IllegalArgumentException> { purger(retentionPeriod = Duration.ZERO) }
            assertFailsWith<IllegalArgumentException> { purger(retentionPeriod = Duration.INFINITE) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `purge runs inside one transaction using the configured retention cutoff`() =
        runBlocking {
            val now = Instant.parse("2026-01-01T00:00:00Z")
            val repository = FakeVehiclePingRepository(databaseNow = now)
            val tx = CountingTransactionalRunner()
            val purger =
                VehiclePingRetentionPurger(
                    repository = repository,
                    tx = tx,
                    backgroundScope = ApplicationBackgroundScope(),
                    retentionPeriod = 5.minutes,
                )

            assertEquals(0, purger.purge())

            assertEquals(1, tx.callCount)
            assertEquals(listOf(now.minus(5.minutes.toJavaDuration())), repository.cutoffs)
        }

    @Test
    fun `a transient purge failure does not stop future purge attempts`() =
        runBlocking {
            val repository = FakeVehiclePingRepository()
            val purger =
                VehiclePingRetentionPurger(
                    repository = repository,
                    tx = CountingTransactionalRunner(),
                    backgroundScope = ApplicationBackgroundScope(),
                    checkInterval = 20.milliseconds,
                )
            repository.throwOnNextPurge = IOException("simulated transient failure")

            try {
                purger.start()
                pollUntil { repository.attemptCount >= 2 && repository.cutoffs.isNotEmpty() }
            } finally {
                purger.stop()
            }

            assertTrue(repository.cutoffs.isNotEmpty())
        }

    @Test
    fun `stop prevents subsequent scheduled purge attempts`() =
        runBlocking {
            val repository = FakeVehiclePingRepository()
            val purger =
                VehiclePingRetentionPurger(
                    repository = repository,
                    tx = CountingTransactionalRunner(),
                    backgroundScope = ApplicationBackgroundScope(),
                    checkInterval = 20.milliseconds,
                )
            purger.start()
            pollUntil { repository.attemptCount >= 1 }

            purger.stop()
            val attemptsAtStop = repository.attemptCount
            delay(150)

            assertEquals(attemptsAtStop, repository.attemptCount)
        }
}
