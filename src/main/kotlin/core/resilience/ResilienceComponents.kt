/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.resilience

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.resilience4j.bulkhead.Bulkhead
import io.github.resilience4j.bulkhead.BulkheadConfig
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig
import io.github.resilience4j.circuitbreaker.event.CircuitBreakerOnStateTransitionEvent
import io.github.resilience4j.core.IntervalFunction
import io.github.resilience4j.retry.Retry
import io.github.resilience4j.retry.RetryConfig
import io.github.resilience4j.timelimiter.TimeLimiter
import io.github.resilience4j.timelimiter.TimeLimiterConfig
import java.time.Duration
import kotlin.math.pow
import kotlin.random.Random

private val logger = KotlinLogging.logger {}

private const val FAILURE_RATE_THRESHOLD = 50f
private const val SLOW_CALL_RATE_THRESHOLD = 50f
private const val CIRCUIT_BREAKER_OPEN_SECONDS = 30L
private const val HALF_OPEN_PROBE_CALLS = 3
private const val RETRY_BACKOFF_BASE = 2.0
private const val DEFAULT_MAX_RETRY_BACKOFF_SECONDS = 10L
private const val HTTP_CLIENT_ERROR_MIN = 400
private const val HTTP_CLIENT_ERROR_MAX = 499
private const val HTTP_REQUEST_TIMEOUT = 408
private const val HTTP_TOO_MANY_REQUESTS = 429
private val HTTP_CLIENT_ERROR_RANGE = HTTP_CLIENT_ERROR_MIN..HTTP_CLIENT_ERROR_MAX
private val TRANSIENT_HTTP_CLIENT_CODES = setOf(HTTP_REQUEST_TIMEOUT, HTTP_TOO_MANY_REQUESTS)

internal fun createCircuitBreaker(
    name: String,
    minimumNumberOfCalls: Int,
    slidingWindowSize: Int,
    slowCallThreshold: Duration,
    shouldIgnoreException: (Throwable) -> Boolean = { false },
): CircuitBreaker {
    val config =
        CircuitBreakerConfig
            .custom()
            .failureRateThreshold(FAILURE_RATE_THRESHOLD)
            .slowCallRateThreshold(SLOW_CALL_RATE_THRESHOLD)
            .slowCallDurationThreshold(slowCallThreshold)
            .waitDurationInOpenState(Duration.ofSeconds(CIRCUIT_BREAKER_OPEN_SECONDS))
            .minimumNumberOfCalls(minimumNumberOfCalls)
            .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
            .slidingWindowSize(slidingWindowSize)
            .permittedNumberOfCallsInHalfOpenState(HALF_OPEN_PROBE_CALLS)

    config.ignoreException(shouldIgnoreException)

    return CircuitBreaker.of(name, config.build()).apply {
        eventPublisher.onStateTransition { event -> logStateTransition(name, event) }
    }
}

@Suppress("CascadingCallWrapping") // KtLint requires builder-chain dots to stay on the preceding line.
internal fun createRetry(
    name: String,
    maxAttempts: Int,
    initialBackoff: Duration,
    shouldRetry: (Throwable) -> Boolean,
    maxBackoff: Duration = Duration.ofSeconds(DEFAULT_MAX_RETRY_BACKOFF_SECONDS),
): Retry =
    Retry
        .of(
            name,
            RetryConfig
                .custom<Any>()
                .maxAttempts(maxAttempts)
                .intervalFunction(fullJitterIntervalFunction(initialBackoff, maxBackoff))
                .retryOnException(shouldRetry)
                .build(),
        ).apply {
            eventPublisher
                .onRetry { event ->
                    logger.warn {
                        "$name retry #${event.numberOfRetryAttempts} " +
                            "(${event.lastThrowable.javaClass.simpleName})"
                    }
                }.onSuccess { event ->
                    if (event.numberOfRetryAttempts > 0) {
                        logger.info { "$name recovered after ${event.numberOfRetryAttempts} retries" }
                    }
                }
        }

internal fun fullJitterIntervalFunction(
    initialBackoff: Duration,
    maxBackoff: Duration = Duration.ofSeconds(DEFAULT_MAX_RETRY_BACKOFF_SECONDS),
    randomLong: (Long, Long) -> Long = { origin, bound -> Random.Default.nextLong(origin, bound) },
): IntervalFunction {
    require(!initialBackoff.isNegative) { "initialBackoff must be non-negative" }
    require(!maxBackoff.isNegative) { "maxBackoff must be non-negative" }
    val initialMs = initialBackoff.toMillis()
    val maxMs = maxBackoff.toMillis()
    return IntervalFunction { attempt ->
        val exponent = maxOf(0, attempt - 1)
        val expMs = (initialMs * RETRY_BACKOFF_BASE.pow(exponent)).toLong()
        val cappedMs = minOf(maxMs, expMs)
        val upperBound = if (cappedMs == Long.MAX_VALUE) Long.MAX_VALUE else maxOf(1L, cappedMs + 1L)
        randomLong(0L, upperBound)
    }
}

internal fun createBulkhead(
    name: String,
    maxConcurrentCalls: Int,
): Bulkhead =
    Bulkhead.of(
        name,
        BulkheadConfig
            .custom()
            .maxConcurrentCalls(maxConcurrentCalls)
            .maxWaitDuration(Duration.ZERO)
            .build(),
    )

internal fun createTimeLimiter(
    name: String,
    timeout: Duration,
): TimeLimiter {
    require(!timeout.isZero && !timeout.isNegative) { "$name timeout must be positive" }

    return TimeLimiter.of(
        name,
        TimeLimiterConfig
            .custom()
            .timeoutDuration(timeout)
            .build(),
    )
}

internal fun isIgnoredClientHttpStatus(statusCode: Int?): Boolean =
    statusCode != null &&
        statusCode in HTTP_CLIENT_ERROR_RANGE &&
        statusCode !in TRANSIENT_HTTP_CLIENT_CODES

private fun logStateTransition(
    dependencyName: String,
    event: CircuitBreakerOnStateTransitionEvent,
) {
    val message = { "$dependencyName circuit-breaker: ${event.stateTransition}" }
    if (event.stateTransition.toState == CircuitBreaker.State.OPEN) {
        logger.error(message)
    } else {
        logger.warn(message)
    }
}
