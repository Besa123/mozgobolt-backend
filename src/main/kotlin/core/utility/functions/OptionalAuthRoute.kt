/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.utility.functions

import com.mozgobolt.core.domain.security.AuthConstants.PROTECT_ENDPOINT_JWT
import com.mozgobolt.core.modules.plugin.AUTH_LIMIT
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.routing.Route
import io.ktor.util.AttributeKey

/**
 * Attribute marking calls on routes with optional JWT auth so invalid, expired, or revoked
 * Bearer tokens degrade to anonymous instead of triggering a 401 challenge.
 */
internal val ALLOW_ANONYMOUS_JWT_FALLBACK_KEY = AttributeKey<Unit>("allow-anonymous-jwt-fallback")

private val OptionalJwtAnonymousFallbackPlugin =
    createRouteScopedPlugin("OptionalJwtAnonymousFallback") {
        onCall { call ->
            call.attributes.put(ALLOW_ANONYMOUS_JWT_FALLBACK_KEY, Unit)
        }
    }

/**
 * Installs the named rate limit and optional JWT authentication around [build].
 * Missing, invalid, expired, or revoked Bearer tokens resolve to an anonymous call (`null` principal).
 */
fun Route.optionalAuthRateLimitedApi(
    limitName: String = AUTH_LIMIT,
    build: Route.() -> Unit,
) {
    rateLimit(RateLimitName(limitName)) {
        install(OptionalJwtAnonymousFallbackPlugin)
        authenticate(PROTECT_ENDPOINT_JWT, optional = true) {
            build()
        }
    }
}
