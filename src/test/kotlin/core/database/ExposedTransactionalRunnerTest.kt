/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.jdbc.Database
import java.lang.reflect.Proxy
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ExposedTransactionalRunnerTest {
    @Test
    fun `transactionalRetrying rejects maxAttempts below one`() {
        val dummyDataSource =
            Proxy.newProxyInstance(DataSource::class.java.classLoader, arrayOf(DataSource::class.java)) { _, _, _ ->
                throw UnsupportedOperationException("no connection expected")
            } as DataSource
        val runner = ExposedTransactionalRunner(Database.connect(dummyDataSource))

        assertFailsWith<IllegalArgumentException> {
            runBlocking { runner.transactionalRetrying(maxAttempts = 0) { "unused" } }
        }
        assertFailsWith<IllegalArgumentException> {
            runBlocking { runner.transactionalRetrying(maxAttempts = -1) { "unused" } }
        }
    }

    @Test
    fun `transactionalRetrying retries 40001 40P01 and 55P03 and backs off with jitter`() =
        runBlocking {
            listOf("40001", "40P01", "55P03").forEach { sqlState ->
                val attempts = AtomicInteger(0)
                val delays = mutableListOf<Long>()

                val result =
                    executeRetryingTransaction(
                        maxAttempts = 3,
                        isTransactionActive = { false },
                        delayMillis = { delays.add(it) },
                    ) {
                        val current = attempts.incrementAndGet()
                        if (current < 3) {
                            throw IllegalStateException("wrapped", SQLException("transient $sqlState", sqlState))
                        }
                        "recovered-$sqlState"
                    }

                assertEquals("recovered-$sqlState", result)
                assertEquals(3, attempts.get())
                assertEquals(2, delays.size)
                assertTrue(delays[0] in 25L..50L, "Expected attempt 1 delay in 25..50 ms, got ${delays[0]}")
                assertTrue(delays[1] in 50L..75L, "Expected attempt 2 delay in 50..75 ms, got ${delays[1]}")
            }
        }

    @Test
    fun `transactionalRetrying rethrows transient failure after exhausting maxAttempts`() =
        runBlocking {
            val attempts = AtomicInteger(0)
            val delays = mutableListOf<Long>()

            val thrown =
                assertFailsWith<SQLException> {
                    executeRetryingTransaction(
                        maxAttempts = 2,
                        isTransactionActive = { false },
                        delayMillis = { delays.add(it) },
                    ) {
                        attempts.incrementAndGet()
                        throw SQLException("serialization conflict", "40001")
                    }
                }

            assertEquals("40001", thrown.sqlState)
            assertEquals(2, attempts.get())
            assertEquals(1, delays.size)
        }

    @Test
    fun `transactionalRetrying does not retry 23505 23503 or non-retryable exceptions`() =
        runBlocking {
            listOf("23505", "23503", "22P02").forEach { sqlState ->
                val attempts = AtomicInteger(0)
                val delays = mutableListOf<Long>()

                val thrown =
                    assertFailsWith<SQLException> {
                        executeRetryingTransaction(
                            maxAttempts = 3,
                            isTransactionActive = { false },
                            delayMillis = { delays.add(it) },
                        ) {
                            attempts.incrementAndGet()
                            throw SQLException("non-retryable $sqlState", sqlState)
                        }
                    }

                assertEquals(sqlState, thrown.sqlState)
                assertEquals(1, attempts.get())
                assertTrue(delays.isEmpty())
            }
        }

    @Test
    fun `transactionalRetrying does not retry inside an already active transaction`() =
        runBlocking {
            val attempts = AtomicInteger(0)
            val delays = mutableListOf<Long>()

            val thrown =
                assertFailsWith<SQLException> {
                    executeRetryingTransaction(
                        maxAttempts = 3,
                        isTransactionActive = { true },
                        delayMillis = { delays.add(it) },
                    ) {
                        attempts.incrementAndGet()
                        throw SQLException("serialization conflict", "40001")
                    }
                }

            assertEquals("40001", thrown.sqlState)
            assertEquals(1, attempts.get())
            assertTrue(delays.isEmpty())
        }

    @Test
    fun `transactionalRetrying propagates CancellationException and Error immediately`() =
        runBlocking {
            val cancelAttempts = AtomicInteger(0)
            assertFailsWith<CancellationException> {
                executeRetryingTransaction(
                    maxAttempts = 3,
                    isTransactionActive = { false },
                    delayMillis = { error("delay must not run") },
                ) {
                    cancelAttempts.incrementAndGet()
                    throw CancellationException("caller cancelled")
                }
            }
            assertEquals(1, cancelAttempts.get())

            val errorAttempts = AtomicInteger(0)
            assertFailsWith<AssertionError> {
                executeRetryingTransaction(
                    maxAttempts = 3,
                    isTransactionActive = { false },
                    delayMillis = { error("delay must not run") },
                ) {
                    errorAttempts.incrementAndGet()
                    throw AssertionError("fatal error")
                }
            }
            assertEquals(1, errorAttempts.get())
        }

    @Test
    fun `default transactionalRetrying rejects maxAttempts below one`() {
        val defaultRunner =
            object : TransactionalRunner {
                override suspend fun <T> transactional(block: suspend () -> T): T = block()

                override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T =
                    block().value
            }

        assertFailsWith<IllegalArgumentException> {
            runBlocking { defaultRunner.transactionalRetrying(maxAttempts = 0) { "unused" } }
        }
        assertFailsWith<IllegalArgumentException> {
            runBlocking { defaultRunner.transactionalRetrying(maxAttempts = -2) { "unused" } }
        }
    }

    @Test
    fun `transactionalRetrying retries nextException and suppressedExceptions without cycling`() =
        runBlocking {
            val nextExceptionAttempts = AtomicInteger(0)
            val nextDelays = mutableListOf<Long>()
            val nextResult =
                executeRetryingTransaction(
                    maxAttempts = 2,
                    isTransactionActive = { false },
                    delayMillis = nextDelays::add,
                ) {
                    if (nextExceptionAttempts.incrementAndGet() == 1) {
                        val root = SQLException("outer", "XX000")
                        root.setNextException(SQLException("deadlock", "40P01"))
                        throw root
                    }
                    "recovered-next"
                }
            assertEquals("recovered-next", nextResult)
            assertEquals(2, nextExceptionAttempts.get())
            assertEquals(1, nextDelays.size)

            val suppressedAttempts = AtomicInteger(0)
            val suppressedDelays = mutableListOf<Long>()
            val suppressedResult =
                executeRetryingTransaction(
                    maxAttempts = 2,
                    isTransactionActive = { false },
                    delayMillis = suppressedDelays::add,
                ) {
                    if (suppressedAttempts.incrementAndGet() == 1) {
                        val root = IllegalStateException("wrapper")
                        root.addSuppressed(SQLException("lock timeout", "55P03"))
                        throw root
                    }
                    "recovered-suppressed"
                }
            assertEquals("recovered-suppressed", suppressedResult)
            assertEquals(2, suppressedAttempts.get())
            assertEquals(1, suppressedDelays.size)

            val cyclicAttempts = AtomicInteger(0)
            val cyclicException = SQLException("cyclic", "23505")
            val partner = IllegalStateException("partner", cyclicException)
            cyclicException.addSuppressed(partner)
            assertFailsWith<SQLException> {
                executeRetryingTransaction(
                    maxAttempts = 3,
                    isTransactionActive = { false },
                    delayMillis = { error("delay must not run") },
                ) {
                    cyclicAttempts.incrementAndGet()
                    throw cyclicException
                }
            }
            assertEquals(1, cyclicAttempts.get())
        }
}
