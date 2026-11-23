/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.idempotency

import com.mozgobolt.core.utility.ApplicationBackgroundScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

class IdempotencyRetentionPurgerTest {
    private class RecordingStore : IdempotencyStore by FakeIdempotencyStore() {
        var attemptCount = 0
            private set
        var throwOnNextPurge: Throwable? = null
        var deletedCountToReturn = 0

        override suspend fun purgeExpiredRecords(): Int {
            attemptCount++
            throwOnNextPurge?.let {
                throwOnNextPurge = null
                throw it
            }
            return deletedCountToReturn
        }
    }

    private suspend fun pollUntil(
        timeoutMs: Long = 3000,
        intervalMs: Long = 15,
        condition: () -> Boolean,
    ) {
        val startedAt = TimeSource.Monotonic.markNow()
        val timeout = timeoutMs.milliseconds
        while (startedAt.elapsedNow() < timeout) {
            if (condition()) return
            delay(intervalMs)
        }
        fail("condition not met within ${timeoutMs}ms")
    }

    @Test
    fun `nonpositive and infinite check intervals are rejected`() {
        val store = RecordingStore()
        val backgroundScope = ApplicationBackgroundScope()

        assertFailsWith<IllegalArgumentException> {
            IdempotencyRetentionPurger(store, backgroundScope, checkInterval = 0.milliseconds)
        }
        assertFailsWith<IllegalArgumentException> {
            IdempotencyRetentionPurger(store, backgroundScope, checkInterval = (-1).milliseconds)
        }
        assertFailsWith<IllegalArgumentException> {
            IdempotencyRetentionPurger(store, backgroundScope, checkInterval = kotlin.time.Duration.INFINITE)
        }
    }

    @Test
    fun `purge delegates to the store`() =
        runBlocking {
            val store = RecordingStore().apply { deletedCountToReturn = 3 }
            val purger =
                IdempotencyRetentionPurger(
                    store = store,
                    backgroundScope = ApplicationBackgroundScope(),
                )

            assertEquals(3, purger.purge())
            assertEquals(1, store.attemptCount)
        }

    @Test
    fun `a failed purge does not stop future cleanup attempts`() =
        runBlocking {
            val store = RecordingStore().apply { throwOnNextPurge = IOException("simulated transient DB failure") }
            val purger =
                IdempotencyRetentionPurger(
                    store = store,
                    backgroundScope = ApplicationBackgroundScope(),
                    checkInterval = 20.milliseconds,
                )

            try {
                purger.start()
                pollUntil { store.attemptCount >= 1 }
                pollUntil { store.attemptCount >= 2 }
            } finally {
                purger.stop()
            }
        }

    @Test
    fun `stop halts future automatic purges`() =
        runBlocking {
            val store = RecordingStore()
            val purger =
                IdempotencyRetentionPurger(
                    store = store,
                    backgroundScope = ApplicationBackgroundScope(),
                    checkInterval = 20.milliseconds,
                )
            purger.start()
            pollUntil { store.attemptCount >= 1 }

            purger.stop()
            val countAtStop = store.attemptCount
            delay(150)

            assertEquals(countAtStop, store.attemptCount)
        }
}
