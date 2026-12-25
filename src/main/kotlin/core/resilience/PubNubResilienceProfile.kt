/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.resilience

import com.pubnub.api.PubNubException
import java.time.Duration

private const val PUBNUB_MINIMUM_NUMBER_OF_CALLS = 10
private const val PUBNUB_CIRCUIT_BREAKER_WINDOW_SIZE = 20
private const val PUBNUB_SLOW_CALL_THRESHOLD_SECONDS = 2L
private const val PUBNUB_MAX_CONCURRENT_CALLS = 32
private const val PUBNUB_DEADLINE_SECONDS = 4L

internal fun createPubNubResiliencePolicy(): ResiliencePolicy =
    ResiliencePolicy(
        circuitBreaker =
            createCircuitBreaker(
                name = "pubNubCircuitBreaker",
                minimumNumberOfCalls = PUBNUB_MINIMUM_NUMBER_OF_CALLS,
                slidingWindowSize = PUBNUB_CIRCUIT_BREAKER_WINDOW_SIZE,
                slowCallThreshold = Duration.ofSeconds(PUBNUB_SLOW_CALL_THRESHOLD_SECONDS),
                shouldIgnoreException = { failure ->
                    failure is PubNubException && isIgnoredClientHttpStatus(failure.statusCode)
                },
            ),
        bulkhead = createBulkhead("pubNubBulkhead", PUBNUB_MAX_CONCURRENT_CALLS),
        timeLimiter = createTimeLimiter("pubNubTimeLimiter", Duration.ofSeconds(PUBNUB_DEADLINE_SECONDS)),
    )
