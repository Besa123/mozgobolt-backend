/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.resilience

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OutboxBackoffTest {
    @Test
    fun `the cap doubles per attempt and stops at five minutes`() {
        val caps = (1..12).map { attempt -> outboxRetryDelayMillis(attempt) { cap -> cap } }

        assertEquals(
            listOf(
                1_000L,
                2_000L,
                4_000L,
                8_000L,
                16_000L,
                32_000L,
                64_000L,
                128_000L,
                256_000L,
                300_000L,
                300_000L,
                300_000L,
            ),
            caps,
        )
    }

    @Test
    fun `full jitter samples inside the inclusive zero to cap range`() {
        val sampled = (1..50).map { attempt -> outboxRetryDelayMillis(attempt) { cap -> cap - 1 } }
        val lowest = (1..50).map { attempt -> outboxRetryDelayMillis(attempt) { 0L } }

        assertTrue(sampled.all { it >= 0L })
        assertTrue(lowest.all { it == 0L })
        assertEquals(1_000L - 1L, sampled.first())
    }

    @Test
    fun `default sampler stays within the five minute cap for every attempt`() {
        val delays = (1..50).map { attempt -> outboxRetryDelayMillis(attempt) }

        assertTrue(delays.all { delay -> delay in 0L..OUTBOX_MAX_BACKOFF_MILLIS })
    }

    @Test
    fun `attempt zero and non-positive caps are rejected`() {
        assertFailsWith<IllegalArgumentException> { outboxRetryDelayMillis(0) }
        assertFailsWith<IllegalArgumentException> { outboxRetryDelayMillis(-1) }
        assertFailsWith<IllegalArgumentException> { outboxRetryDelayMillis(attempt = 1, maxBackoffMillis = 0) }
        assertFailsWith<IllegalArgumentException> { outboxRetryDelayMillis(attempt = 1, maxBackoffMillis = -1) }
    }
}
