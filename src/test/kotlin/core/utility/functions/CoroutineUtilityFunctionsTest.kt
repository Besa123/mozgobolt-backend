/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.utility.functions

import com.mozgobolt.core.domain.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class CoroutineUtilityFunctionsTest {
    @Test
    fun `sync catching returns success`() {
        assertEquals(AppResult.Success(42), runSyncCatching { 42 })
    }

    @Test
    fun `sync catching maps regular failures and runs its finalizer`() {
        var finalized = false
        val result =
            runSyncCatching(
                mapException = { it.message ?: "unknown" },
                onFinally = { finalized = true },
            ) {
                error("boom")
            }

        assertEquals(AppResult.Error("boom"), result)
        assertTrue(finalized)
    }

    @Test
    fun `sync catching propagates cancellation and fatal errors`() {
        val cancellation = CancellationException("cancelled")
        val fatalError = AssertionError("fatal")

        assertSame(
            cancellation,
            assertFailsWith<CancellationException> { runSyncCatching { throw cancellation } },
        )
        assertSame(fatalError, assertFailsWith<AssertionError> { runSyncCatching { throw fatalError } })
    }

    @Test
    fun `suspend catching returns success`() =
        runBlocking {
            assertEquals(AppResult.Success(42), runSuspendCatching { 42 })
        }

    @Test
    fun `suspend catching maps regular failures`() =
        runBlocking {
            val result =
                runSuspendCatching(mapException = { it.message ?: "unknown" }) {
                    error("boom")
                }

            assertEquals(AppResult.Error("boom"), result)
        }

    @Test
    fun `suspend catching propagates cancellation and fatal errors`() {
        val cancellation = CancellationException("cancelled")
        val fatalError = AssertionError("fatal")

        assertSame(
            cancellation,
            assertFailsWith<CancellationException> {
                runBlocking { runSuspendCatching { throw cancellation } }
            },
        )
        assertSame(
            fatalError,
            assertFailsWith<AssertionError> {
                runBlocking { runSuspendCatching { throw fatalError } }
            },
        )
    }

    @Test
    fun `cancelling the caller while suspended still cancels the job`() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            val job =
                launch {
                    runSuspendCatching {
                        started.complete(Unit)
                        delay(10_000)
                    }
                }

            started.await()
            job.cancelAndJoin()

            assertTrue(job.isCancelled)
            assertFalse(job.isActive)
        }

    @Test
    fun `cancellation after the block returns is still propagated`() =
        runBlocking {
            val job =
                launch {
                    runSuspendCatching {
                        currentCoroutineContext().cancel()
                        42
                    }
                }

            job.join()

            assertTrue(job.isCancelled)
        }

    @Test
    fun `cancellation handler maps block cancellation while caller is active`() =
        runBlocking {
            val cancellation = CancellationException("block cancelled")
            val result =
                runSuspendCatchingWithCancellationHandler(
                    mapException = { it },
                    onCancellation = { AppResult.Error(it) },
                ) {
                    throw cancellation
                }

            assertSame(cancellation, result.errorOrNull())
        }

    @Test
    fun `cancellation handler cannot map caller cancellation`() =
        runBlocking {
            val started = CompletableDeferred<Unit>()
            var handlerCalled = false
            val job =
                launch {
                    runSuspendCatchingWithCancellationHandler(
                        mapException = { it },
                        onCancellation = {
                            handlerCalled = true
                            AppResult.Error(it)
                        },
                    ) {
                        started.complete(Unit)
                        awaitCancellation()
                    }
                }

            started.await()
            job.cancelAndJoin()

            assertFalse(handlerCalled)
            assertTrue(job.isCancelled)
        }

    @Test
    fun `runWhileActive rejects a result produced after cancellation`() =
        runBlocking {
            var returned = false
            val job =
                launch {
                    returned =
                        runWhileActive {
                            currentCoroutineContext().cancel()
                            42
                        } == 42
                }

            job.join()

            assertFalse(returned)
            assertTrue(job.isCancelled)
        }

    @Test
    fun `finalizer failure does not replace cancellation`() {
        val cancellation = CancellationException("cancelled")
        val cleanupFailure = IllegalStateException("cleanup failed")
        var finalized = false

        val propagated =
            assertFailsWith<CancellationException> {
                runBlocking {
                    runSuspendCatching(
                        onFinally = {
                            finalized = true
                            throw cleanupFailure
                        },
                    ) {
                        throw cancellation
                    }
                }
            }

        assertSame(cancellation, propagated)
        assertSame(cleanupFailure, propagated.suppressed.single())
        assertTrue(finalized)
    }

    @Test
    fun `finalizer failure propagates after a successful block`() {
        val cleanupFailure = IllegalStateException("cleanup failed")

        val propagated =
            assertFailsWith<IllegalStateException> {
                runBlocking {
                    runSuspendCatching(
                        onFinally = { throw cleanupFailure },
                    ) {
                        42
                    }
                }
            }

        assertSame(cleanupFailure, propagated)
    }

    @Test
    fun `runNonCancellableCleanup invokes onTimeout without throwing when cleanup stalls`() {
        runTest {
            var timedOut = false

            runNonCancellableCleanup(
                timeout = 50.milliseconds,
                onTimeout = { timedOut = true },
            ) {
                delay(5.seconds)
            }

            assertTrue(timedOut)
            assertFailsWith<IllegalArgumentException> {
                runNonCancellableCleanup(timeout = Duration.ZERO) {}
            }
        }
    }

    @Test
    fun `runSuspendWithFailureCleanup skips cleanup on success and runs on failure`() {
        runBlocking {
            var cleanedUp = false

            val value =
                runSuspendWithFailureCleanup(
                    cleanupTimeout = 1.seconds,
                    onFailureOrCancellation = { cleanedUp = true },
                ) {
                    "ok"
                }

            assertEquals("ok", value)
            assertFalse(cleanedUp)

            val primary = IllegalStateException("primary")
            val secondary = IllegalArgumentException("cleanup")
            val thrown =
                assertFailsWith<IllegalStateException> {
                    runSuspendWithFailureCleanup(
                        cleanupTimeout = 1.seconds,
                        onFailureOrCancellation = {
                            cleanedUp = true
                            throw secondary
                        },
                    ) {
                        throw primary
                    }
                }

            assertEquals(primary.message, thrown.message)
            assertEquals(secondary.message, thrown.suppressed.single().message)
            assertTrue(cleanedUp)
        }
    }

    @Test
    fun `runSuspendWithFailureCleanup runs cleanup under NonCancellable on caller cancellation`() {
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            var cleanedUp = false

            val job =
                launch {
                    runSuspendWithFailureCleanup(
                        cleanupTimeout = 1.seconds,
                        onFailureOrCancellation = {
                            delay(10)
                            cleanedUp = true
                        },
                    ) {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }

            entered.await()
            job.cancelAndJoin()

            assertTrue(cleanedUp)
        }
    }

    @Test
    fun `runWithCleanup always runs cleanup and preserves primary failure with suppressed secondary`() {
        var cleanedUp = false
        val value = runWithCleanup(cleanup = { cleanedUp = true }) { 99 }
        assertEquals(99, value)
        assertTrue(cleanedUp)

        val primary = IllegalStateException("primary")
        val secondary = IllegalArgumentException("cleanup")
        val thrown =
            assertFailsWith<IllegalStateException> {
                runWithCleanup(cleanup = { throw secondary }) { throw primary }
            }
        assertSame(primary, thrown)
        assertSame(secondary, thrown.suppressed.single())
    }

    @Test
    fun `runWithFailureCleanup skips cleanup on success and preserves primary failure`() {
        var cleanedUp = false
        val value = runWithFailureCleanup(onFailure = { cleanedUp = true }) { "ok" }
        assertEquals("ok", value)
        assertFalse(cleanedUp)

        val primary = IllegalStateException("primary")
        val secondary = IllegalArgumentException("cleanup")
        val thrown =
            assertFailsWith<IllegalStateException> {
                runWithFailureCleanup(
                    onFailure = {
                        cleanedUp = true
                        throw secondary
                    },
                ) {
                    throw primary
                }
            }
        assertTrue(cleanedUp)
        assertSame(primary, thrown)
        assertSame(secondary, thrown.suppressed.single())
    }

    @Test
    fun `bracket skips release when acquire fails and always releases once acquired`() {
        var released = false
        assertFailsWith<IllegalStateException> {
            bracket(
                acquire = { throw IllegalStateException("acquire failed") },
                release = { released = true },
            ) {
                "unreachable"
            }
        }
        assertFalse(released)

        var releasedValue: String? = null
        val output =
            bracket(
                acquire = { "resource" },
                release = { releasedValue = it },
            ) { resource ->
                "$resource-used"
            }
        assertEquals("resource-used", output)
        assertEquals("resource", releasedValue)
    }

    @Test
    fun `useAndZero clears byte array on normal return and exception`() {
        val secret = byteArrayOf(1, 2, 3, 4)
        val sum = secret.useAndZero { bytes -> bytes.sum() }
        assertEquals(10, sum)
        assertTrue(secret.all { it == 0.toByte() })

        val failingSecret = byteArrayOf(9, 8, 7)
        assertFailsWith<IllegalStateException> {
            failingSecret.useAndZero { throw IllegalStateException("boom") }
        }
        assertTrue(failingSecret.all { it == 0.toByte() })
    }

    @Test
    fun `runSuspendWithCleanup runs bounded NonCancellable cleanup on success, failure, and cancellation`() {
        runBlocking {
            var cleanedUp = false
            val result =
                runSuspendWithCleanup(
                    cleanupTimeout = 1.seconds,
                    cleanup = { cleanedUp = true },
                ) {
                    "done"
                }
            assertEquals("done", result)
            assertTrue(cleanedUp)

            val primary = IllegalStateException("primary")
            val secondary = IllegalArgumentException("cleanup")
            val thrown =
                assertFailsWith<IllegalStateException> {
                    runSuspendWithCleanup(
                        cleanupTimeout = 1.seconds,
                        cleanup = { throw secondary },
                    ) {
                        throw primary
                    }
                }
            assertEquals(primary.message, thrown.message)
            assertEquals(secondary.message, thrown.suppressed.single().message)

            val entered = CompletableDeferred<Unit>()
            var cancelledCleanupRan = false
            val job =
                launch {
                    runSuspendWithCleanup(
                        cleanupTimeout = 1.seconds,
                        cleanup = {
                            delay(10)
                            cancelledCleanupRan = true
                        },
                    ) {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
            entered.await()
            job.cancelAndJoin()
            assertTrue(cancelledCleanupRan)
        }
    }

    @Test
    fun `bracketSuspend skips release when acquire fails and releases under NonCancellable on cancel`() {
        runBlocking {
            var released = false
            assertFailsWith<IllegalStateException> {
                bracketSuspend(
                    acquire = { throw IllegalStateException("acquire failed") },
                    release = { released = true },
                    cleanupTimeout = 1.seconds,
                ) {
                    "unreachable"
                }
            }
            assertFalse(released)

            val entered = CompletableDeferred<Unit>()
            var releasedResource: String? = null
            val job =
                launch {
                    bracketSuspend(
                        acquire = { "stream" },
                        release = { resource ->
                            delay(10)
                            releasedResource = resource
                        },
                        cleanupTimeout = 1.seconds,
                    ) {
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
            entered.await()
            job.cancelAndJoin()
            assertEquals("stream", releasedResource)
        }
    }
}
