/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.domain.security.DpopReplayCache
import com.mozgobolt.core.domain.security.DpopReplayResult
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

private const val DEFAULT_MAX_ENTRIES = 100_000

/**
 * Bounded in-memory [DpopReplayCache] for single-instance or test deployments. Fails closed when
 * saturated with active non-expired entries after sweeping expired ones.
 */
class InMemoryDpopReplayCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val nowProvider: () -> Instant = Instant::now,
) : DpopReplayCache {
    private val entries = ConcurrentHashMap<String, Instant>()

    init {
        require(maxEntries > 0) { "DPoP replay cache maxEntries must be positive" }
    }

    override suspend fun markIfFresh(
        jkt: String,
        jti: String,
        ttl: Duration,
    ): DpopReplayResult {
        require(jkt.isNotBlank()) { "DPoP jkt must not be blank" }
        require(jti.isNotBlank()) { "DPoP jti must not be blank" }
        require(ttl.inWholeMilliseconds > 0L) { "DPoP replay TTL must be at least one millisecond" }

        val now = nowProvider()
        val expiresAt = now.plusNanos(ttl.inWholeNanoseconds)
        if (entries.size >= maxEntries) {
            entries.entries.removeIf { entry -> !entry.value.isAfter(now) }
        }

        val key = "$jkt:$jti"
        var outcome: DpopReplayResult = DpopReplayResult.StoreUnavailable
        entries.compute(key) { _, existingExpiresAt ->
            when {
                existingExpiresAt != null && existingExpiresAt.isAfter(now) -> {
                    outcome = DpopReplayResult.Replayed
                    existingExpiresAt
                }

                existingExpiresAt == null && entries.size >= maxEntries -> {
                    outcome = DpopReplayResult.StoreUnavailable
                    null
                }

                else -> {
                    outcome = DpopReplayResult.Accepted
                    expiresAt
                }
            }
        }
        return outcome
    }
}
