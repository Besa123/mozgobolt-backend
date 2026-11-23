/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class PerHostJitterTest {
    @Test
    fun `defaultPerHostJitter is deterministic and bounded within zero to maxJitter`() {
        val maxJitter = 15.seconds
        val first = defaultPerHostJitter(maxJitter = maxJitter, hostSeed = "host-a:1234")
        val second = defaultPerHostJitter(maxJitter = maxJitter, hostSeed = "host-a:1234")

        assertEquals(first, second)
        assertTrue(first >= Duration.ZERO)
        assertTrue(first <= maxJitter)
    }

    @Test
    fun `defaultPerHostJitter returns zero for nonpositive or infinite maxJitter`() {
        assertEquals(Duration.ZERO, defaultPerHostJitter(Duration.ZERO, hostSeed = "host-a:1234"))
        assertEquals(Duration.ZERO, defaultPerHostJitter((-10).milliseconds, hostSeed = "host-a:1234"))
        assertEquals(Duration.ZERO, defaultPerHostJitter(Duration.INFINITE, hostSeed = "host-a:1234"))
    }
}
