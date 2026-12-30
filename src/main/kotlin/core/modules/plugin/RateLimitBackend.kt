/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.data.ratelimit.RedisRateLimitStore
import com.mozgobolt.core.utility.functions.runSuspendCatching
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.Application
import io.ktor.server.plugins.ratelimit.RateLimitProviderConfig
import io.ktor.server.plugins.ratelimit.RateLimiter
import io.ktor.util.AttributeKey
import kotlin.time.Duration

private val logger = KotlinLogging.logger {}
private val RATE_LIMIT_BACKEND_ATTRIBUTE = AttributeKey<RateLimitBackend>("rate-limit-backend")

/**
 * Backing implementation for both Ktor's route rate limiters and weighted GCRA budgets.
 * Production uses [RedisRateLimitBackend] when Redis/Valkey is configured and
 * [LocalRateLimitBackend] otherwise, eliminating nullable store branching at call sites.
 */
interface RateLimitBackend {
    /** Installs the underlying rate limiter on [config] for [bucket]. */
    fun configure(
        config: RateLimitProviderConfig,
        bucket: String,
        limit: Int,
        refillPeriod: Duration,
    )

    /** Atomically consumes [weight] tokens from [policy] for [requestKey]. */
    suspend fun tryConsumeWeighted(
        policy: WeightedRateLimitPolicy,
        requestKey: String,
        weight: Int,
    ): RateLimiter.State

    /** Reports whether the backend is ready to serve requests (used by `/ready`). */
    suspend fun isReady(): Boolean
}

/** In-process [RateLimitBackend] used in local development and unit tests without Redis/Valkey. */
class LocalRateLimitBackend internal constructor(
    private val weightedLimiter: InMemoryGcraLimiter,
) : RateLimitBackend {
    constructor() : this(InMemoryGcraLimiter())

    override fun configure(
        config: RateLimitProviderConfig,
        bucket: String,
        limit: Int,
        refillPeriod: Duration,
    ) {
        config.rateLimiter(limit = limit, refillPeriod = refillPeriod)
    }

    override suspend fun tryConsumeWeighted(
        policy: WeightedRateLimitPolicy,
        requestKey: String,
        weight: Int,
    ): RateLimiter.State =
        weightedLimiter.tryConsume(
            key = "${policy.bucket}\u0000$requestKey",
            limit = policy.limit,
            window = policy.window,
            weight = weight,
        )

    override suspend fun isReady(): Boolean = true
}

/** Shared Redis/Valkey [RateLimitBackend] backed by [RedisRateLimitStore]. */
class RedisRateLimitBackend(
    private val store: RedisRateLimitStore,
) : RateLimitBackend {
    override fun configure(
        config: RateLimitProviderConfig,
        bucket: String,
        limit: Int,
        refillPeriod: Duration,
    ) {
        config.rateLimiter { _, key ->
            store.rateLimiter(bucket = bucket, requestKey = key, limit = limit, refillPeriod = refillPeriod)
        }
    }

    override suspend fun tryConsumeWeighted(
        policy: WeightedRateLimitPolicy,
        requestKey: String,
        weight: Int,
    ): RateLimiter.State {
        val limiter =
            store.rateLimiter(
                bucket = policy.bucket,
                requestKey = requestKey,
                limit = policy.limit,
                refillPeriod = policy.window,
            )
        return limiter.tryConsume(weight)
    }

    override suspend fun isReady(): Boolean {
        val result =
            runSuspendCatching { store.ping() }
                .map { true }
                .onError { failure ->
                    logger.warn {
                        "Readiness check shared rate-limit backend failed (${failure.javaClass.simpleName})"
                    }
                }
        return result.getOrElse { false }
    }
}

internal fun Application.installRateLimitBackend(backend: RateLimitBackend) {
    attributes.put(RATE_LIMIT_BACKEND_ATTRIBUTE, backend)
}

internal fun Application.rateLimitBackend(): RateLimitBackend =
    attributes.computeIfAbsent(RATE_LIMIT_BACKEND_ATTRIBUTE) { LocalRateLimitBackend() }
