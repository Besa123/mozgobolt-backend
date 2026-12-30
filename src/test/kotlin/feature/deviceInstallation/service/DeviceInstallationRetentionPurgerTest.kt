/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.service

import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationRepository
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallation
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationError
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.toJavaDuration

class DeviceInstallationRetentionPurgerTest {
    @Test
    fun `nonpositive and infinite intervals or retention periods are rejected`() {
        val backgroundScope = ApplicationBackgroundScope()
        val repository = FakeDeviceInstallationRepository(Instant.EPOCH)
        try {
            fun purger(
                checkInterval: Duration = 20.milliseconds,
                retentionPeriod: Duration = DEFAULT_DEVICE_INSTALLATION_IDLE_DAYS.days,
            ) = DeviceInstallationRetentionPurger(
                repository = repository,
                tx = CountingTransactionalRunner(),
                backgroundScope = backgroundScope,
                checkInterval = checkInterval,
                retentionPeriod = retentionPeriod,
            )

            assertFailsWith<IllegalArgumentException> { purger(checkInterval = Duration.ZERO) }
            assertFailsWith<IllegalArgumentException> { purger(checkInterval = Duration.INFINITE) }
            assertFailsWith<IllegalArgumentException> { purger(retentionPeriod = Duration.ZERO) }
            assertFailsWith<IllegalArgumentException> { purger(retentionPeriod = Duration.INFINITE) }
        } finally {
            backgroundScope.cancel()
        }
    }

    @Test
    fun `purge deletes idle device installations across bounded chunks while skipping held users`() =
        runBlocking {
            val databaseNow = Instant.parse("2026-06-01T00:00:00Z")
            val repository = FakeDeviceInstallationRepository(databaseNow)
            repository.batchesToReturn.addAll(listOf(500, 120))
            val tx = CountingTransactionalRunner()
            val heldUsers = setOf(11L, 22L)
            val legalHoldChecker =
                object : LegalHoldChecker {
                    override suspend fun hasActiveHoldForUser(userId: Long): Boolean = userId in heldUsers

                    override suspend fun findActiveHeldUserIds(): Set<Long> = heldUsers

                    override suspend fun hasAnyActiveHold(): Boolean = true

                    override suspend fun hasGlobalActiveHold(): Boolean = false
                }
            val backgroundScope = ApplicationBackgroundScope()
            val purger =
                DeviceInstallationRetentionPurger(
                    repository = repository,
                    tx = tx,
                    backgroundScope = backgroundScope,
                    retentionPeriod = 90.days,
                    batchSize = 500,
                    legalHoldChecker = legalHoldChecker,
                )

            try {
                assertEquals(620, purger.purge())
                assertEquals(2, tx.callCount)
                val expectedCutoff = databaseNow.minus(90.days.toJavaDuration())
                assertEquals(listOf(expectedCutoff, expectedCutoff), repository.cutoffs)
                assertEquals(listOf(heldUsers, heldUsers), repository.excludedUsers)
            } finally {
                backgroundScope.cancel()
            }
        }

    @Test
    fun `failed purge does not kill periodic loop and stop halts future ticks`() =
        runBlocking {
            val repository = FakeDeviceInstallationRepository(Instant.EPOCH)
            repository.throwOnNextDelete = IOException("transient failure")
            val backgroundScope = ApplicationBackgroundScope()
            val purger =
                DeviceInstallationRetentionPurger(
                    repository = repository,
                    tx = CountingTransactionalRunner(),
                    backgroundScope = backgroundScope,
                    checkInterval = 20.milliseconds,
                )

            try {
                purger.start()
                pollUntil { repository.cutoffs.isNotEmpty() }

                purger.stop()
                val callsAtStop = repository.attemptCount
                delay(120)
                assertEquals(callsAtStop, repository.attemptCount)
            } finally {
                purger.stop()
                backgroundScope.cancel()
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

    private class FakeDeviceInstallationRepository(
        private val databaseNow: Instant,
    ) : DeviceInstallationRepository {
        val cutoffs = mutableListOf<Instant>()
        val excludedUsers = mutableListOf<Set<Long>>()
        val batchesToReturn = ArrayDeque<Int>()
        var attemptCount = 0
            private set
        var throwOnNextDelete: Throwable? = null

        override suspend fun currentDatabaseTime(): Instant = databaseNow

        override suspend fun deleteIdleBefore(
            cutoff: Instant,
            excludeUserIds: Set<Long>,
            limit: Int,
        ): Int {
            attemptCount++
            throwOnNextDelete?.let { failure ->
                throwOnNextDelete = null
                throw failure
            }
            cutoffs += cutoff
            excludedUsers += excludeUserIds
            return if (batchesToReturn.isEmpty()) 0 else batchesToReturn.removeFirst()
        }

        override suspend fun register(
            userId: Long,
            installationId: String,
            platform: DevicePlatform,
            now: Instant,
        ): AppResult<DeviceInstallation, DeviceInstallationError> = error("not exercised")

        override suspend fun findAllForUser(userId: Long): List<DeviceInstallation> = error("not exercised")

        override suspend fun findLatestIdForUser(userId: Long): Long? = error("not exercised")

        override suspend fun findPageForUser(
            userId: Long,
            afterId: Long?,
            throughId: Long,
            limit: Int,
        ): List<DeviceInstallation> = error("not exercised")

        override suspend fun deleteForUser(
            userId: Long,
            installationId: String,
        ): Boolean = error("not exercised")

        override suspend fun deleteByIdForUser(
            userId: Long,
            id: Long,
        ): Boolean = error("not exercised")

        override suspend fun deleteAllForUser(userId: Long): Int = error("not exercised")

        override suspend fun deleteIfCurrent(installation: DeviceInstallation): Boolean = error("not exercised")
    }
}
