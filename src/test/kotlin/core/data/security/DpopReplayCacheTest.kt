/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.data.ratelimit.RedisDpopReplayCache
import com.mozgobolt.core.domain.security.DpopReplayCache
import com.mozgobolt.core.domain.security.DpopReplayResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds

class DpopReplayCacheTest {
    @Test
    fun `accepts fresh jti, rejects replay, and isolates by jkt`() =
        runBlocking {
            val now = Instant.parse("2026-08-01T12:00:00Z")
            val cache = InMemoryDpopReplayCache(nowProvider = { now })
            val jktA = "jkt-${UUID.randomUUID()}"
            val jktB = "jkt-${UUID.randomUUID()}"
            val jti = "jti-${UUID.randomUUID()}"

            assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jktA, jti, 180.seconds))
            assertEquals(DpopReplayResult.Replayed, cache.markIfFresh(jktA, jti, 180.seconds))
            assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jktB, jti, 180.seconds))
        }

    @Test
    fun `allows reuse after TTL expiry and sweeps expired entries when at capacity`() =
        runBlocking {
            var now = Instant.parse("2026-08-01T12:00:00Z")
            val cache = InMemoryDpopReplayCache(maxEntries = 3, nowProvider = { now })
            val jkt = "jkt-${UUID.randomUUID()}"

            assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jkt, "jti-1", 60.seconds))
            assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jkt, "jti-2", 60.seconds))
            assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jkt, "jti-3", 60.seconds))

            // Within TTL: capacity is saturated with active entries, so new jti fails closed.
            now = now.plusSeconds(59)
            assertEquals(DpopReplayResult.Replayed, cache.markIfFresh(jkt, "jti-1", 60.seconds))
            assertEquals(DpopReplayResult.StoreUnavailable, cache.markIfFresh(jkt, "jti-4", 60.seconds))

            // Once TTL elapses, sweep clears expired entries and jti-1 / jti-4 are accepted.
            now = now.plusSeconds(2)
            assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jkt, "jti-1", 60.seconds))
            assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jkt, "jti-4", 60.seconds))
        }

    @Test
    fun `concurrent markIfFresh calls admit exactly one caller for the same jkt and jti`() =
        runBlocking {
            val now = Instant.parse("2026-08-01T12:00:00Z")
            val cache = InMemoryDpopReplayCache(nowProvider = { now })
            val jkt = "jkt-${UUID.randomUUID()}"
            val jti = "jti-${UUID.randomUUID()}"

            val outcomes =
                coroutineScope {
                    (1..32)
                        .map {
                            async(Dispatchers.Default) {
                                cache.markIfFresh(jkt, jti, 180.seconds)
                            }
                        }.awaitAll()
                }

            assertEquals(1, outcomes.count { it == DpopReplayResult.Accepted })
            assertEquals(31, outcomes.count { it == DpopReplayResult.Replayed })
        }

    @Test
    fun `DpopReplayCache implementations enforce identical LSP preconditions`() =
        runBlocking {
            val runtimeSecret = UUID.randomUUID().toString()
            val inMemory: DpopReplayCache = InMemoryDpopReplayCache()
            val redis = RedisDpopReplayCache("redis://127.0.0.1:6379", "ns", runtimeSecret)
            try {
                listOf<DpopReplayCache>(inMemory, redis).forEach { cache ->
                    assertFailsWith<IllegalArgumentException> { cache.markIfFresh(" ", "jti-1", 10.seconds) }
                    assertFailsWith<IllegalArgumentException> { cache.markIfFresh("jkt-1", " ", 10.seconds) }
                    assertFailsWith<IllegalArgumentException> { cache.markIfFresh("jkt-1", "jti-1", Duration.ZERO) }
                    assertFailsWith<IllegalArgumentException> {
                        cache.markIfFresh("jkt-1", "jti-1", 500.microseconds)
                    }
                }
            } finally {
                redis.stop()
            }
        }

    @Test
    fun `RedisDpopReplayCache rejects blank config and unstarted store fails closed`() =
        runBlocking {
            val runtimeSecret = UUID.randomUUID().toString()
            assertFailsWith<IllegalArgumentException> {
                RedisDpopReplayCache("redis://127.0.0.1:6379", "   ", runtimeSecret)
            }
            assertFailsWith<IllegalArgumentException> {
                RedisDpopReplayCache("redis://127.0.0.1:6379", "ns", " ")
            }

            val unstarted = RedisDpopReplayCache("redis://127.0.0.1:6379", "ns", runtimeSecret)
            assertEquals(
                DpopReplayResult.StoreUnavailable,
                unstarted.markIfFresh("jkt-${UUID.randomUUID()}", "jti-${UUID.randomUUID()}", 180.seconds),
            )
            unstarted.stop()
        }
}
