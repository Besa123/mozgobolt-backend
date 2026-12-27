/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.domain.security.DpopReplayCache
import com.mozgobolt.core.domain.security.DpopReplayResult
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Shared Design-by-Contract LSP suite for [DpopReplayCache] implementations. */
abstract class DpopReplayCacheContractTest {
    protected abstract fun createCache(nowProvider: () -> Instant): DpopReplayCache

    @Test
    fun `first jti is accepted, duplicate under same jkt is replayed, and distinct jkt is isolated`() {
        runBlocking {
            val now = Instant.parse("2026-06-01T12:00:00Z")
            val cache = createCache { now }
            val jktA = "jkt-${UUID.randomUUID()}"
            val jktB = "jkt-${UUID.randomUUID()}"
            val jti = "jti-${UUID.randomUUID()}"

            assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jktA, jti, 60.seconds))
            assertEquals(DpopReplayResult.Replayed, cache.markIfFresh(jktA, jti, 60.seconds))
            assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jktB, jti, 60.seconds))
        }
    }

    @Test
    fun `preconditions reject blank jkt, blank jti, and non-positive ttl while accepting 1ms`() {
        runBlocking {
            val now = Instant.parse("2026-06-01T12:00:00Z")
            val cache = createCache { now }
            val jkt = "jkt-${UUID.randomUUID()}"
            val jti = "jti-${UUID.randomUUID()}"

            assertFailsWith<IllegalArgumentException> { cache.markIfFresh(" ", jti, 60.seconds) }
            assertFailsWith<IllegalArgumentException> { cache.markIfFresh(jkt, "", 60.seconds) }
            assertFailsWith<IllegalArgumentException> { cache.markIfFresh(jkt, jti, 0.milliseconds) }
            assertFailsWith<IllegalArgumentException> { cache.markIfFresh(jkt, jti, (-1).milliseconds) }
            assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jkt, jti, 1.milliseconds))
        }
    }

    @Test
    fun `expired jti is accepted again after ttl elapses`() {
        runBlocking {
            var now = Instant.parse("2026-06-01T12:00:00Z")
            val cache = createCache { now }
            val jkt = "jkt-${UUID.randomUUID()}"
            val jti = "jti-${UUID.randomUUID()}"

            assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jkt, jti, 5.seconds))
            assertEquals(DpopReplayResult.Replayed, cache.markIfFresh(jkt, jti, 5.seconds))

            now = now.plusSeconds(6)
            assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jkt, jti, 5.seconds))
        }
    }
}

class InMemoryDpopReplayCacheContractTest : DpopReplayCacheContractTest() {
    override fun createCache(nowProvider: () -> Instant): DpopReplayCache =
        InMemoryDpopReplayCache(nowProvider = nowProvider)
}
