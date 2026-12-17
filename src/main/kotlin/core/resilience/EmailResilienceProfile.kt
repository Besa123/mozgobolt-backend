/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.resilience

import com.mozgobolt.core.data.email.PermanentEmailDeliveryException
import java.time.Duration

private const val EMAIL_MAX_CONCURRENT_CALLS = 20
private const val EMAIL_MINIMUM_NUMBER_OF_CALLS = 10
private const val EMAIL_CIRCUIT_BREAKER_WINDOW_SIZE = 20
private const val EMAIL_SLOW_CALL_THRESHOLD_SECONDS = 5L
private const val EMAIL_DEADLINE_SECONDS = 15L

/**
 * Email is sent only by the durable `user_email_outbox` worker, which owns bounded retries with
 * full-jitter backoff. The immediate resilience policy therefore keeps the circuit breaker,
 * bulkhead and deadline but deliberately has no retry loop of its own; nesting one here would
 * multiply attempts during a provider outage.
 */
internal fun createEmailResiliencePolicy(): ResiliencePolicy =
    ResiliencePolicy(
        circuitBreaker =
            createCircuitBreaker(
                name = "emailCircuitBreaker",
                minimumNumberOfCalls = EMAIL_MINIMUM_NUMBER_OF_CALLS,
                slidingWindowSize = EMAIL_CIRCUIT_BREAKER_WINDOW_SIZE,
                slowCallThreshold = Duration.ofSeconds(EMAIL_SLOW_CALL_THRESHOLD_SECONDS),
                shouldIgnoreException = { it is PermanentEmailDeliveryException },
            ),
        // Match the outbox worker's batch size so a claimed batch isn't needlessly rejected.
        bulkhead = createBulkhead("emailBulkhead", EMAIL_MAX_CONCURRENT_CALLS),
        timeLimiter = createTimeLimiter("emailTimeLimiter", Duration.ofSeconds(EMAIL_DEADLINE_SECONDS)),
    )
