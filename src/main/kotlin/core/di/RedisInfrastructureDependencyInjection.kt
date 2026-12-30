/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.di

import com.mozgobolt.core.data.ratelimit.RedisDpopReplayCache
import com.mozgobolt.core.data.ratelimit.RedisRateLimitStore
import com.mozgobolt.core.data.ratelimit.RedisSseConnectionLeaseStore
import com.mozgobolt.core.data.security.InMemoryDpopReplayCache
import com.mozgobolt.core.domain.security.DpopReplayCache
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.AppEnvironment
import com.mozgobolt.core.modules.plugin.LocalRateLimitBackend
import com.mozgobolt.core.modules.plugin.NoOpSseConnectionLeaseStore
import com.mozgobolt.core.modules.plugin.RateLimitBackend
import com.mozgobolt.core.modules.plugin.RedisRateLimitBackend
import com.mozgobolt.core.modules.plugin.SseConnectionLeaseStore
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.plugins.di.dependencies

internal fun Application.configureRedisInfrastructureDependencies(
    appConfig: AppConfig,
    appEnv: AppEnvironment,
) {
    val redisUrl = appConfig.redis.url
    if (redisUrl.isBlank()) {
        dependencies {
            provide<RateLimitBackend> { LocalRateLimitBackend() }
            provide<SseConnectionLeaseStore> { NoOpSseConnectionLeaseStore }
            provide<DpopReplayCache> { InMemoryDpopReplayCache() }
        }
        return
    }

    val namespace = "${appConfig.jwt.issuer}:${appConfig.jwt.audience}"
    val rateLimitKeySecret =
        secretOrFallback(appConfig.security.rateLimitHmacKey, "RATE_LIMIT_HMAC_KEY", appEnv) {
            "non-prod-rate-limit-v1:$namespace"
        }
    val rateLimitStore = RedisRateLimitStore(redisUrl, namespace, rateLimitKeySecret)
    val sseLeaseStore = RedisSseConnectionLeaseStore(redisUrl, namespace, rateLimitKeySecret)
    val dpopReplayCache = RedisDpopReplayCache(redisUrl, namespace, rateLimitKeySecret)
    monitor.subscribe(ApplicationStopped) { rateLimitStore.stop() }
    rateLimitStore.start()
    monitor.subscribe(ApplicationStopped) { sseLeaseStore.stop() }
    sseLeaseStore.start()
    monitor.subscribe(ApplicationStopped) { dpopReplayCache.stop() }
    dpopReplayCache.start()

    dependencies {
        provide<RateLimitBackend> { RedisRateLimitBackend(rateLimitStore) }
        provide<SseConnectionLeaseStore> { sseLeaseStore }
        provide<DpopReplayCache> { dpopReplayCache }
    }
}
