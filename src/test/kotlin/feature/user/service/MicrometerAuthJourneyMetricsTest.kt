/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.feature.user.domain.AuthJourneyMetrics
import com.mozgobolt.feature.user.domain.NoOpAuthJourneyMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MicrometerAuthJourneyMetricsTest {
    @Test
    fun `classifies requests by server-error status and records latency`() {
        val registry = SimpleMeterRegistry()
        val metrics = MicrometerAuthJourneyMetrics(registry)

        metrics.recordAuthRequest(1_000_000, statusCode = 200)
        metrics.recordAuthRequest(2_000_000, statusCode = 401)
        metrics.recordAuthRequest(3_000_000, statusCode = 500)
        metrics.recordAuthRequest(4_000_000, statusCode = 503)

        val success =
            registry.get("mozgobolt.auth.journey.requests").tag("result", "success").counter()
        val error =
            registry.get("mozgobolt.auth.journey.requests").tag("result", "error").counter()
        assertEquals(2.0, success.count())
        assertEquals(2.0, error.count())

        val duration = registry.get("mozgobolt.auth.journey.duration").timer()
        assertEquals(4, duration.count())
        assertEquals(10_000_000.0, duration.totalTime(TimeUnit.NANOSECONDS))
    }

    @Test
    fun `prometheus scrape exports expected metric names without double total suffix`() {
        val registry =
            PrometheusMeterRegistry(PrometheusConfig.DEFAULT).apply {
                config().commonTags("version", "test-build")
            }
        val metrics = MicrometerAuthJourneyMetrics(registry)
        metrics.recordAuthRequest(25_000_000, statusCode = 200)
        metrics.recordAuthRequest(120_000_000, statusCode = 503)

        val scraped = registry.scrape()
        assertTrue(scraped.contains("mozgobolt_auth_journey_requests_total{"), scraped)
        assertFalse(scraped.contains("requests_total_total"), scraped)
        assertTrue(scraped.contains("mozgobolt_auth_journey_duration_seconds_bucket{"), scraped)
        assertTrue(scraped.contains("""version="test-build""""), scraped)
    }

    @Test
    fun `no-op metrics accept calls without side effects`() {
        val metrics: AuthJourneyMetrics = NoOpAuthJourneyMetrics
        metrics.recordAuthRequest(1, statusCode = 200)
    }
}
