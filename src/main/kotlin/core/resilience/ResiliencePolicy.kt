/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.resilience

import io.github.resilience4j.bulkhead.Bulkhead
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.kotlin.bulkhead.executeSuspendFunction
import io.github.resilience4j.kotlin.circuitbreaker.executeSuspendFunction
import io.github.resilience4j.kotlin.retry.executeSuspendFunction
import io.github.resilience4j.retry.Retry
import io.github.resilience4j.timelimiter.TimeLimiter
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Applies one dependency's resilience controls in a deliberate order:
 * bulkhead -> circuit breaker -> total deadline -> retry -> dependency call.
 *
 * A saturated bulkhead fails before affecting breaker statistics. The breaker measures one
 * logical call, including its retries. The deadline bounds the complete retry sequence.
 */
class ResiliencePolicy(
    /** Circuit breaker that tracks failures for this dependency. */
    val circuitBreaker: CircuitBreaker,
    /** Optional retry policy applied within the total deadline. */
    val retry: Retry? = null,
    /** Optional concurrency limit applied before the circuit breaker. */
    val bulkhead: Bulkhead? = null,
    /** Optional deadline covering the complete retry sequence. */
    val timeLimiter: TimeLimiter? = null,
) {
    private val stages: List<ExecutionStage> =
        buildList {
            bulkhead?.let { bh ->
                add(
                    object : ExecutionStage {
                        override suspend fun <T> run(next: suspend () -> T): T = bh.executeSuspendFunction(next)
                    },
                )
            }
            add(
                object : ExecutionStage {
                    override suspend fun <T> run(next: suspend () -> T): T = circuitBreaker.executeSuspendFunction(next)
                },
            )
            timeLimiter?.let { limiter ->
                add(
                    object : ExecutionStage {
                        override suspend fun <T> run(next: suspend () -> T): T = executeTimeLimited(limiter, next)
                    },
                )
            }
            retry?.let { r ->
                add(
                    object : ExecutionStage {
                        override suspend fun <T> run(next: suspend () -> T): T = r.executeSuspendFunction(next)
                    },
                )
            }
        }

    /** Returns a copy of this policy with a newly configured total-call deadline. */
    fun withTimeLimiter(
        name: String,
        timeout: Duration,
    ): ResiliencePolicy =
        ResiliencePolicy(
            circuitBreaker = circuitBreaker,
            retry = retry,
            bulkhead = bulkhead,
            timeLimiter = createTimeLimiter(name, timeout),
        )

    /** Executes [block] under the configured concurrency, circuit, deadline, and retry controls. */
    suspend fun <T> execute(block: suspend () -> T): T = runStage(0, block)

    private suspend fun <T> runStage(
        index: Int,
        block: suspend () -> T,
    ): T =
        if (index == stages.size) {
            block()
        } else {
            stages[index].run { runStage(index + 1, block) }
        }
}

private interface ExecutionStage {
    suspend fun <T> run(next: suspend () -> T): T
}

private data class TimeLimiterOutcome<T>(
    val value: T,
)

private suspend fun <T> executeTimeLimited(
    timeLimiter: TimeLimiter,
    block: suspend () -> T,
): T {
    // Only convert an inner deadline expiry into TimeoutException so outer cancellation propagates intact.
    val timeoutMillis = timeLimiter.timeLimiterConfig.timeoutDuration.toMillis()
    val outcome =
        withTimeoutOrNull(timeoutMillis.milliseconds) {
            TimeLimiterOutcome(block())
        }
    if (outcome == null) {
        val timeoutException = TimeLimiter.createdTimeoutExceptionWithName(timeLimiter.name, null)
        timeLimiter.onError(timeoutException)
        throw timeoutException
    }
    timeLimiter.onSuccess()
    return outcome.value
}
