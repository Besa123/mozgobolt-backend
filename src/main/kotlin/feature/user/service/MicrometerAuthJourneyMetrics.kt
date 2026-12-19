/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.feature.user.domain.AuthJourneyMetrics
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import java.time.Duration
import java.util.concurrent.TimeUnit

private const val SERVER_ERROR_MIN_STATUS = 500

// Threshold-aligned histogram buckets for the auth-journey latency SLI. Re-bucket here when the
// product-defined SLO latency target is fixed; the SLO percentile must be computable exactly.
private val AUTH_SLO_BUCKET_50MS = Duration.ofMillis(50)
private val AUTH_SLO_BUCKET_100MS = Duration.ofMillis(100)
private val AUTH_SLO_BUCKET_250MS = Duration.ofMillis(250)
private val AUTH_SLO_BUCKET_500MS = Duration.ofMillis(500)
private val AUTH_SLO_BUCKET_1S = Duration.ofMillis(1_000)
private val AUTH_SLO_BUCKET_2_5S = Duration.ofMillis(2_500)
private val AUTH_SLO_BUCKET_5S = Duration.ofMillis(5_000)
private val AUTH_SLO_BUCKET_10S = Duration.ofMillis(10_000)

class MicrometerAuthJourneyMetrics(
    registry: MeterRegistry,
) : AuthJourneyMetrics {
    private val successRequests =
        Counter
            .builder("mozgobolt.auth.journey.requests")
            .description("Auth-journey requests that completed without a server-side error")
            .tag("result", "success")
            .register(registry)
    private val errorRequests =
        Counter
            .builder("mozgobolt.auth.journey.requests")
            .description("Auth-journey requests that failed server-side (5xx)")
            .tag("result", "error")
            .register(registry)
    private val requestDuration =
        Timer
            .builder("mozgobolt.auth.journey.duration")
            .description("Auth-journey request latency")
            .serviceLevelObjectives(
                AUTH_SLO_BUCKET_50MS,
                AUTH_SLO_BUCKET_100MS,
                AUTH_SLO_BUCKET_250MS,
                AUTH_SLO_BUCKET_500MS,
                AUTH_SLO_BUCKET_1S,
                AUTH_SLO_BUCKET_2_5S,
                AUTH_SLO_BUCKET_5S,
                AUTH_SLO_BUCKET_10S,
            )
            .register(registry)

    override fun recordAuthRequest(
        elapsedNanos: Long,
        statusCode: Int,
    ) {
        require(elapsedNanos >= 0) { "elapsedNanos must not be negative" }
        requestDuration.record(elapsedNanos, TimeUnit.NANOSECONDS)
        if (statusCode >= SERVER_ERROR_MIN_STATUS) {
            errorRequests.increment()
        } else {
            successRequests.increment()
        }
    }
}
