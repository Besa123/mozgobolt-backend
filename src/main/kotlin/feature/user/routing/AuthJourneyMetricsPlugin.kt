/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.routing.API_V1_PREFIX
import com.mozgobolt.feature.user.domain.AuthJourneyMetrics
import com.mozgobolt.feature.user.domain.NoOpAuthJourneyMetrics
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.request.path
import io.ktor.util.AttributeKey
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val SERVER_ERROR_MIN_STATUS = 500

/** Configuration for [AuthJourneyMetricsPlugin]. */
class AuthJourneyMetricsConfig {
    var metrics: AuthJourneyMetrics = NoOpAuthJourneyMetrics

    /** Request-path prefix identifying the auth journey; the SLI covers it and every route beneath it. */
    var pathPrefix: String = "$API_V1_PREFIX/auth"
}

private val AUTH_STARTED_AT = AttributeKey<TimeMark>("auth-journey-started-at")

private fun String.matchesAuthJourneyPrefix(prefix: String): Boolean {
    val normalized = prefix.trimEnd('/')
    return this == normalized || startsWith("$normalized/")
}

/**
 * Records one availability + latency sample per auth-journey request at the application boundary.
 * Unmatched 404 responses (e.g., scanner traffic) are excluded so they cannot dilute the error
 * budget; 5xx responses are always counted even when emitted by pre-routing plugins.
 */
val AuthJourneyMetricsPlugin =
    createApplicationPlugin("AuthJourneyMetrics", ::AuthJourneyMetricsConfig) {
        val metrics = pluginConfig.metrics
        val pathPrefix = pluginConfig.pathPrefix

        onCall { call ->
            if (call.request.path().matchesAuthJourneyPrefix(pathPrefix)) {
                call.attributes.put(AUTH_STARTED_AT, TimeSource.Monotonic.markNow())
            }
        }

        on(ResponseSent) { call ->
            val startedAt = call.attributes.takeOrNull(AUTH_STARTED_AT) ?: return@on
            val status = call.response.status()?.value ?: SERVER_ERROR_MIN_STATUS
            if (status != HttpStatusCode.NotFound.value) {
                metrics.recordAuthRequest(startedAt.elapsedNow().inWholeNanoseconds, status)
            }
        }
    }
