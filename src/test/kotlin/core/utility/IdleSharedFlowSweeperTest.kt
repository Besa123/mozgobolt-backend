/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.utility

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val TEST_AWAIT_TIMEOUT = 2.seconds

class IdleSharedFlowSweeperTest {
    @Test
    fun `nonpositive and infinite sweep intervals are rejected`() {
        val scope = ApplicationBackgroundScope()
        try {
            assertFailsWith<IllegalArgumentException> {
                IdleSharedFlowSweeper(scope, sweep = {}, sweepInterval = Duration.ZERO)
            }
            assertFailsWith<IllegalArgumentException> {
                IdleSharedFlowSweeper(scope, sweep = {}, sweepInterval = Duration.INFINITE)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `sweep once invokes the registry cleanup`() {
        val scope = ApplicationBackgroundScope()
        val sweepCount = AtomicInteger()
        val sweeper =
            IdleSharedFlowSweeper(
                backgroundScope = scope,
                sweep = { sweepCount.incrementAndGet() },
            )

        repeat(2) { sweeper.sweepOnce() }

        assertEquals(2, sweepCount.get())
        scope.cancel()
    }

    @Test
    fun `periodic sweeping stops when the sweeper is stopped`() =
        runBlocking {
            val scope = ApplicationBackgroundScope()
            val sweepCount = AtomicInteger()
            val sweeper =
                IdleSharedFlowSweeper(
                    backgroundScope = scope,
                    sweep = { sweepCount.incrementAndGet() },
                    sweepInterval = 20.milliseconds,
                )

            try {
                sweeper.start()
                withTimeout(TEST_AWAIT_TIMEOUT) {
                    while (sweepCount.get() < 2) delay(5.milliseconds)
                }

                sweeper.stop()
                val countAtStop = sweepCount.get()
                delay(100.milliseconds)

                assertEquals(countAtStop, sweepCount.get())
            } finally {
                sweeper.stop()
                scope.cancelAndJoin()
            }
        }
}
