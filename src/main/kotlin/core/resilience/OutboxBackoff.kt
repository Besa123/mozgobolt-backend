/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.resilience

import kotlin.random.Random

/** First retry delay cap before full jitter is applied. */
internal const val OUTBOX_INITIAL_BACKOFF_MILLIS = 1_000L

/** Upper bound for a single outbox retry delay. */
internal const val OUTBOX_MAX_BACKOFF_MILLIS = 300_000L

private const val MAX_BACKOFF_EXPONENT = 9

/**
 * Full-jitter exponential backoff for durable outbox retries.
 *
 * [attempt] is the one-based attempt that just failed, so `attempt = 1` returns a delay in
 * `[0, 1_000]` ms. The cap doubles per attempt and stops at [maxBackoffMillis]. The actual delay is
 * sampled uniformly from `[0, cap]`; callers that need deterministic scheduling (tests) can pass a
 * fixed [randomMillis] sampler. The helper is shared by every outbox worker so retry policy cannot
 * drift per feature.
 */
internal fun outboxRetryDelayMillis(
    attempt: Int,
    maxBackoffMillis: Long = OUTBOX_MAX_BACKOFF_MILLIS,
    randomMillis: (Long) -> Long = ::defaultOutboxRandomDelay,
): Long {
    require(attempt >= 1) { "Outbox retry attempt must be at least 1, got $attempt" }
    require(maxBackoffMillis > 0) { "Outbox max backoff must be positive, got $maxBackoffMillis" }
    val exponent = (attempt - 1).coerceIn(0, MAX_BACKOFF_EXPONENT)
    val cap = minOf(maxBackoffMillis, OUTBOX_INITIAL_BACKOFF_MILLIS shl exponent)
    return randomMillis(cap).coerceIn(0L, cap)
}

private fun defaultOutboxRandomDelay(capMillis: Long): Long = Random.nextLong(capMillis + 1L)
