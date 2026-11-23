/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LockoutPolicyTest {
    private val now = Instant.parse("2030-01-02T03:04:05Z")

    @Test
    fun `does not lock below the failure threshold`() {
        for (attempts in 0 until LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK) {
            assertNull(LockoutPolicy.calculateLockUntil(attempts, now), "attempts=$attempts should not lock yet")
        }
    }

    @Test
    fun `locks for one minute on the first attempt over the threshold`() {
        assertLockDuration(attempts = LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK, expectedMinutes = 1)
    }

    @Test
    fun `doubles the lockout duration for each additional failure`() {
        assertLockDuration(attempts = LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK + 1, expectedMinutes = 2)
        assertLockDuration(attempts = LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK + 2, expectedMinutes = 4)
        assertLockDuration(attempts = LockoutPolicy.MAX_ATTEMPTS_BEFORE_LOCK + 3, expectedMinutes = 8)
    }

    @Test
    fun `caps the lockout duration at thirty minutes`() {
        assertLockDuration(attempts = 10, expectedMinutes = 30)
        assertLockDuration(attempts = 100, expectedMinutes = 30)
        assertLockDuration(attempts = Int.MAX_VALUE, expectedMinutes = 30)
    }

    @Test
    fun `a negative failure count never locks and does not throw`() {
        assertNull(LockoutPolicy.calculateLockUntil(-1, now))
        assertNull(LockoutPolicy.calculateLockUntil(Int.MIN_VALUE, now))
    }

    @Test
    fun `zero failures never locks`() {
        assertNull(LockoutPolicy.calculateLockUntil(0, now))
    }

    private fun assertLockDuration(
        attempts: Int,
        expectedMinutes: Long,
    ) {
        assertEquals(
            now.plusSeconds(expectedMinutes * 60),
            LockoutPolicy.calculateLockUntil(attempts, now),
            "attempts=$attempts should lock from the supplied database time",
        )
    }
}
