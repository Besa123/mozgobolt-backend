/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.toJavaDuration

class UserSecurityDataRetentionPurgerTest {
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

    @Test
    fun `nonpositive and infinite purge intervals are rejected`() {
        val backgroundScope = ApplicationBackgroundScope()
        try {
            fun purger(checkInterval: kotlin.time.Duration) =
                UserSecurityDataRetentionPurger(
                    userRepository = FakeUserRepository(),
                    emailOutboxRepository = RecordingUserEmailOutboxRepository(),
                    tx = CountingTransactionalRunner(),
                    backgroundScope = backgroundScope,
                    checkInterval = checkInterval,
                )

            assertFailsWith<IllegalArgumentException> { purger(0.milliseconds) }
            assertFailsWith<IllegalArgumentException> { purger(kotlin.time.Duration.INFINITE) }
        } finally {
            backgroundScope.cancel()
        }
    }

    @Test
    fun `purge runs token and outbox cleanup atomically with bounded retention cutoffs`() =
        kotlinx.coroutines.runBlocking {
            val now = Instant.parse("2026-03-01T00:00:00Z")
            val userRepository =
                FakeUserRepository().apply {
                    authenticationTokensToPurge = 3
                    databaseNow = now
                }
            val outboxRepository =
                RecordingUserEmailOutboxRepository().apply {
                    enqueue(
                        userId = 1,
                        type = com.mozgobolt.feature.user.domain.model.UserEmailType.VERIFICATION,
                        tokenHash = "expired-hash",
                        rawToken = "expired-raw",
                        expiresAt = now.minusSeconds(1),
                    )
                    enqueue(
                        userId = 1,
                        type = com.mozgobolt.feature.user.domain.model.UserEmailType.PASSWORD_RESET,
                        tokenHash = "active-hash",
                        rawToken = "active-raw",
                        expiresAt = now.plusSeconds(60),
                    )
                }
            val tx = CountingTransactionalRunner()
            val purger =
                UserSecurityDataRetentionPurger(
                    userRepository = userRepository,
                    emailOutboxRepository = outboxRepository,
                    tx = tx,
                    backgroundScope = ApplicationBackgroundScope(),
                )

            assertEquals(4, purger.purge())
            assertEquals(1, tx.callCount)
            assertEquals(7.days, ONE_TIME_TOKEN_RETENTION_PERIOD)
            assertEquals(
                listOf(now to now.minus(7.days.toJavaDuration())),
                userRepository.authenticationTokenPurgeCutoffs,
            )
            assertEquals(listOf("active-hash"), outboxRepository.pending.map { it.tokenHash })
        }
}
