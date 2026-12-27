/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.routing.dto.response.respondProblem
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.ratelimit.RateLimiter
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

const val TELEMETRY_POINTS_LIMIT = "telemetry-points-limit"
const val TELEMETRY_POINTS_MAX_PER_WINDOW = 1_200
val TELEMETRY_POINTS_WINDOW: Duration = 60.seconds

const val UPLOAD_BYTES_LIMIT = "upload-bytes-limit"
const val UPLOAD_KIB_MAX_PER_WINDOW = 20_480
val UPLOAD_KIB_WINDOW: Duration = 60.seconds

private const val BYTES_PER_KIB = 1024.0
private const val MILLIS_PER_SECOND = 1000.0
private const val MILLIS_PER_SECOND_LONG = 1000L
private const val LOCAL_GCRA_MAX_ENTRIES = 10_000
private const val EVICTION_BATCH_DIVISOR = 10
internal val LOCAL_WEIGHTED_LIMITER_ATTRIBUTE = AttributeKey<InMemoryGcraLimiter>("local-weighted-gcra-limiter")

/** Policy descriptor for atomic cost/byte-weighted GCRA rate-limit buckets. */
data class WeightedRateLimitPolicy(
    val bucket: String,
    val limit: Int,
    val window: Duration,
)

/** Converts a file/payload byte length into whole KiB tokens (at least `1`). */
fun bytesToRateLimitKib(byteCount: Long): Int =
    ceil(byteCount.coerceAtLeast(1L) / BYTES_PER_KIB).toLong().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

/** Reads the staged upload file size on [ioDispatcher]. */
@Suppress("RedundantSuspendModifier")
suspend fun readFileSizeBytes(
    file: Path,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): Long = withContext(ioDispatcher) { Files.size(file) }

/**
 * Atomically consumes [weight] tokens from [policy] for the current caller (user ID or source IP).
 * Uses shared Valkey/Redis GCRA when configured (fail-closed `503` on store outage); otherwise uses
 * an in-process GCRA limiter. Responds with `429 RATE_LIMITED` and RFC 9651 headers when exhausted.
 */
suspend fun consumeWeightedRateLimit(
    call: ApplicationCall,
    policy: WeightedRateLimitPolicy,
    weight: Int,
    requestKey: String = call.userOrSourceIpRateLimitKey(),
): Boolean {
    require(weight > 0) { "Rate-limit weight must be positive" }
    val safeWeight = weight
    val store = call.application.attributes.getOrNull(RATE_LIMIT_STORE_ATTRIBUTE)
    val state =
        if (store != null) {
            val limiter =
                store.rateLimiter(
                    bucket = policy.bucket,
                    requestKey = requestKey,
                    limit = policy.limit,
                    refillPeriod = policy.window,
                )
            limiter.tryConsume(safeWeight)
        } else {
            val local =
                call.application.attributes.computeIfAbsent(LOCAL_WEIGHTED_LIMITER_ATTRIBUTE) {
                    InMemoryGcraLimiter()
                }
            local.tryConsume(
                key = "${policy.bucket}\u0000$requestKey",
                limit = policy.limit,
                window = policy.window,
                weight = safeWeight,
            )
        }
    return applyWeightedRateLimitState(call, policy, state)
}

private suspend fun applyWeightedRateLimitState(
    call: ApplicationCall,
    policy: WeightedRateLimitPolicy,
    state: RateLimiter.State,
): Boolean {
    val windowSeconds = policy.window.inWholeSeconds.coerceAtLeast(1L)
    return when (state) {
        is RateLimiter.State.Available -> {
            val resetEpochSeconds = state.refillAtTimeMillis / MILLIS_PER_SECOND_LONG
            val deltaSeconds =
                max(0L, resetEpochSeconds - System.currentTimeMillis() / MILLIS_PER_SECOND_LONG)
                    .coerceIn(0L, windowSeconds)
            call.response.headers.append(
                "RateLimit",
                """"${policy.bucket}";r=${state.remainingTokens};t=$deltaSeconds""",
            )
            call.response.headers.append(
                "RateLimit-Policy",
                """"${policy.bucket}";q=${state.limit};w=$windowSeconds""",
            )
            true
        }

        is RateLimiter.State.Exhausted -> {
            val retryAfterSeconds =
                ceil(state.toWait.inWholeMilliseconds / MILLIS_PER_SECOND).toLong().coerceAtLeast(1L)
            call.response.headers.append(
                "RateLimit",
                """"${policy.bucket}";r=0;t=$retryAfterSeconds""",
            )
            call.response.headers.append(
                "RateLimit-Policy",
                """"${policy.bucket}";q=${policy.limit};w=$windowSeconds""",
            )
            call.response.headers.append(HttpHeaders.RetryAfter, retryAfterSeconds.toString())
            call.respondProblem(
                status = HttpStatusCode.TooManyRequests,
                code = "RATE_LIMITED",
                detail = "Rate-limit budget exceeded for ${policy.bucket}. Retry after $retryAfterSeconds seconds.",
            )
            false
        }
    }
}

/**
 * In-process GCRA fallback limiter used only when no shared Valkey/Redis store is configured
 * (local development and unit tests). Enforces exact weighted capacity with bounded memory.
 */
internal class InMemoryGcraLimiter(
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val maxEntries: Int = LOCAL_GCRA_MAX_ENTRIES,
) {
    private val lock = Any()
    private val tatByKey = HashMap<String, Double>()

    init {
        require(maxEntries > 0) { "Rate limiter maxEntries must be greater than zero" }
    }

    fun tryConsume(
        key: String,
        limit: Int,
        window: Duration,
        weight: Int,
    ): RateLimiter.State {
        require(limit > 0) { "Rate limit must be greater than zero" }
        require(weight > 0) { "Rate-limit request weight must be greater than zero" }
        val periodMs = window.inWholeMilliseconds.toDouble()
        require(periodMs > 0.0) { "Rate-limit window must be at least one millisecond" }
        if (weight > limit) {
            return RateLimiter.State.Exhausted(window)
        }
        return synchronized(lock) {
            val now = clockMillis().toDouble()
            if (tatByKey.size >= maxEntries && !tatByKey.containsKey(key)) {
                evictIfAtCapacityLocked(now)
            }
            val emission = periodMs / limit
            val increment = emission * weight
            val tat = max(now, tatByKey[key] ?: now)
            val newTat = tat + increment
            val allowAt = newTat - periodMs
            if (now < allowAt) {
                val waitMs = ceil(allowAt - now).toLong().coerceAtLeast(1L)
                RateLimiter.State.Exhausted(waitMs.milliseconds)
            } else {
                tatByKey[key] = newTat
                val remaining = floor(max(0.0, (now + periodMs - newTat) / emission)).toInt()
                RateLimiter.State.Available(remaining, limit, ceil(newTat).toLong())
            }
        }
    }

    private fun evictIfAtCapacityLocked(now: Double) {
        tatByKey.entries.removeIf { it.value <= now }
        if (tatByKey.size < maxEntries) return

        val excess = tatByKey.size - maxEntries + 1
        val batchTarget = (maxEntries / EVICTION_BATCH_DIVISOR).coerceAtLeast(1)
        val toEvictCount = maxOf(excess, batchTarget).coerceAtMost(tatByKey.size)
        tatByKey.entries
            .asSequence()
            .sortedBy { it.value }
            .take(toEvictCount)
            .map { it.key }
            .toList()
            .forEach { evictKey -> tatByKey.remove(evictKey) }
    }
}
