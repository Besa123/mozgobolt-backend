/*
 * SPDX-License-Identifier: Apache-2.0
 */

// Rate-limit identifiers are public configuration keys, not secrets.
@file:Suppress("HardcodedCredentials")

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.data.ratelimit.RedisDpopReplayCache
import com.mozgobolt.core.data.ratelimit.RedisRateLimitStore
import com.mozgobolt.core.data.ratelimit.RedisSseConnectionLeaseStore
import com.mozgobolt.core.domain.security.DpopReplayCache
import com.mozgobolt.core.modules.appEnvironment
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.RateLimitProviderConfig
import io.ktor.server.plugins.ratelimit.RateLimiter
import io.ktor.util.AttributeKey
import java.time.Instant
import kotlin.math.ceil
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

const val AUTH_LIMIT = "auth-limit"
const val API_LIMIT = "api-limit"
const val UPLOAD_LIMIT = "upload-limit"
private const val RATE_LIMIT_HEADER = "RateLimit"
private const val RATE_LIMIT_POLICY_HEADER = "RateLimit-Policy"
private const val X_RATE_LIMIT_LIMIT_HEADER = "X-RateLimit-Limit"
private const val X_RATE_LIMIT_REMAINING_HEADER = "X-RateLimit-Remaining"
private const val X_RATE_LIMIT_RESET_HEADER = "X-RateLimit-Reset"
private const val MILLIS_PER_SECOND = 1000.0
private const val MILLIS_PER_SECOND_LONG = 1000L
internal val RATE_LIMIT_STORE_ATTRIBUTE = AttributeKey<RedisRateLimitStore>("shared-rate-limit-store")
internal val SSE_CONNECTION_LEASE_STORE_ATTRIBUTE =
    AttributeKey<SseConnectionLeaseStore>("shared-sse-connection-lease-store")
internal val DPOP_REPLAY_CACHE_ATTRIBUTE = AttributeKey<DpopReplayCache>("shared-dpop-replay-cache")
private val RATE_LIMIT_SNAPSHOT_ATTRIBUTE = AttributeKey<RateLimitHeaderSnapshot>("ietf-rate-limit-snapshot")

internal fun ApplicationCall.sourceIpRateLimitKey(): String {
    val sourceIp = request.origin.remoteHost
    return "ip:${canonicalizeIpOrNull(sourceIp) ?: sourceIp}"
}

internal fun ApplicationCall.userOrSourceIpRateLimitKey(): String {
    val userId = currentUserIdOrNull()
    return if (userId == null) sourceIpRateLimitKey() else "user:$userId"
}

private data class RateLimitHeaderSnapshot(
    val policy: String,
    val limit: Int,
    val remaining: Int,
    val resetSeconds: Long,
    val windowSeconds: Long,
)

private val IetfRateLimitHeadersPlugin =
    createApplicationPlugin("IetfRateLimitHeaders") {
        onCallRespond { call, _ ->
            appendIetfRateLimitHeaders(call)
        }
    }

internal fun appendIetfRateLimitHeaders(call: ApplicationCall) {
    val snapshot = call.attributes.getOrNull(RATE_LIMIT_SNAPSHOT_ATTRIBUTE) ?: return
    val headers = call.response.headers
    if (headers[RATE_LIMIT_HEADER] == null) {
        headers.append(
            RATE_LIMIT_HEADER,
            """"${snapshot.policy}";r=${snapshot.remaining};t=${snapshot.resetSeconds}""",
        )
    }
    if (headers[RATE_LIMIT_POLICY_HEADER] == null) {
        headers.append(
            RATE_LIMIT_POLICY_HEADER,
            """"${snapshot.policy}";q=${snapshot.limit};w=${snapshot.windowSeconds}""",
        )
    }
}

fun Application.configureRateLimit() {
    val rateLimitStore = configureRedisRateLimitAndSseStores()

    install(RateLimit) {
        global {
            configureRateLimiter(rateLimitStore, bucket = "global", limit = 150, refillPeriod = 60.seconds)
            requestKey { call -> call.sourceIpRateLimitKey() }
        }

        register(RateLimitName(AUTH_LIMIT)) {
            configureRateLimiter(rateLimitStore, bucket = AUTH_LIMIT, limit = 5, refillPeriod = 60.seconds)
            requestKey { call -> call.sourceIpRateLimitKey() }
        }

        register(RateLimitName(API_LIMIT)) {
            configureRateLimiter(rateLimitStore, bucket = API_LIMIT, limit = 60, refillPeriod = 60.seconds)
            requestKey { call -> call.userOrSourceIpRateLimitKey() }
        }

        register(RateLimitName(UPLOAD_LIMIT)) {
            configureRateLimiter(rateLimitStore, bucket = UPLOAD_LIMIT, limit = 10, refillPeriod = 60.seconds)
            requestKey { call -> call.userOrSourceIpRateLimitKey() }
        }
    }

    install(IetfRateLimitHeadersPlugin)
}

private fun Application.configureRedisRateLimitAndSseStores(): RedisRateLimitStore? {
    val redisUrl =
        environment.config
            .propertyOrNull("app.redis.url")
            ?.getString()
            .orEmpty()
    if (redisUrl.isBlank()) return null

    val issuer =
        environment.config
            .propertyOrNull("app.jwt.issuer")
            ?.getString()
            .orEmpty()
    val audience =
        environment.config
            .propertyOrNull("app.jwt.audience")
            ?.getString()
            .orEmpty()
    val appEnv = appEnvironment()
    val configuredRateLimitKey =
        environment.config
            .propertyOrNull("app.security.rateLimitHmacKey")
            ?.run { getString().takeIf(String::isNotBlank) }
    val rateLimitKeySecret =
        when {
            configuredRateLimitKey != null -> {
                configuredRateLimitKey
            }

            appEnv.isProductionHardened -> {
                error("RATE_LIMIT_HMAC_KEY must be configured when Redis is enabled in production")
            }

            else -> {
                "non-prod-rate-limit-v1:$issuer:$audience"
            }
        }
    val namespace = "$issuer:$audience"
    val rateLimitStore = RedisRateLimitStore(redisUrl, namespace, rateLimitKeySecret)
    val sseLeaseStore = RedisSseConnectionLeaseStore(redisUrl, namespace, rateLimitKeySecret)
    val dpopReplayCache = RedisDpopReplayCache(redisUrl, namespace, rateLimitKeySecret)
    monitor.subscribe(ApplicationStopped) { rateLimitStore.stop() }
    rateLimitStore.start()
    attributes.put(RATE_LIMIT_STORE_ATTRIBUTE, rateLimitStore)
    monitor.subscribe(ApplicationStopped) { sseLeaseStore.stop() }
    sseLeaseStore.start()
    attributes.put(SSE_CONNECTION_LEASE_STORE_ATTRIBUTE, sseLeaseStore)
    monitor.subscribe(ApplicationStopped) { dpopReplayCache.stop() }
    dpopReplayCache.start()
    attributes.put(DPOP_REPLAY_CACHE_ATTRIBUTE, dpopReplayCache)
    return rateLimitStore
}

private fun RateLimitProviderConfig.configureRateLimiter(
    store: RedisRateLimitStore?,
    bucket: String,
    limit: Int,
    refillPeriod: Duration,
) {
    if (store == null) {
        rateLimiter(limit = limit, refillPeriod = refillPeriod)
    } else {
        rateLimiter { _, key ->
            store.rateLimiter(bucket = bucket, requestKey = key, limit = limit, refillPeriod = refillPeriod)
        }
    }

    val windowSeconds = refillPeriod.inWholeSeconds.coerceAtLeast(1L)
    modifyResponse { call, state ->
        when (state) {
            is RateLimiter.State.Available -> {
                val resetEpochSeconds = state.refillAtTimeMillis / MILLIS_PER_SECOND_LONG
                val deltaSeconds =
                    maxOf(0L, resetEpochSeconds - Instant.now().epochSecond).coerceIn(0L, windowSeconds)
                call.attributes.put(
                    RATE_LIMIT_SNAPSHOT_ATTRIBUTE,
                    RateLimitHeaderSnapshot(
                        policy = bucket,
                        limit = state.limit,
                        remaining = state.remainingTokens,
                        resetSeconds = deltaSeconds,
                        windowSeconds = windowSeconds,
                    ),
                )
                if (call.response.headers[X_RATE_LIMIT_LIMIT_HEADER] == null) {
                    call.response.headers.append(X_RATE_LIMIT_LIMIT_HEADER, state.limit.toString())
                    call.response.headers.append(X_RATE_LIMIT_REMAINING_HEADER, state.remainingTokens.toString())
                    call.response.headers.append(X_RATE_LIMIT_RESET_HEADER, resetEpochSeconds.toString())
                }
            }

            is RateLimiter.State.Exhausted -> {
                val retryAfterSeconds =
                    ceil(state.toWait.inWholeMilliseconds / MILLIS_PER_SECOND).toLong().coerceAtLeast(1L)
                call.attributes.put(
                    RATE_LIMIT_SNAPSHOT_ATTRIBUTE,
                    RateLimitHeaderSnapshot(
                        policy = bucket,
                        limit = limit,
                        remaining = 0,
                        resetSeconds = retryAfterSeconds,
                        windowSeconds = windowSeconds,
                    ),
                )
                if (call.response.headers[HttpHeaders.RetryAfter] == null) {
                    call.response.headers.append(HttpHeaders.RetryAfter, retryAfterSeconds.toString())
                }
            }
        }
    }
}
