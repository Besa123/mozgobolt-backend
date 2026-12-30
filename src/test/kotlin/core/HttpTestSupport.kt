/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core

import com.auth0.jwt.JWTVerifier
import com.mozgobolt.core.data.security.AesGcmPaginationCursorCodec
import com.mozgobolt.core.data.security.DpopProofVerifier
import com.mozgobolt.core.data.security.InMemoryDpopReplayCache
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.domain.security.DpopVerifier
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.core.modules.metrics.PrometheusMetrics
import com.mozgobolt.core.modules.plugin.LocalRateLimitBackend
import com.mozgobolt.core.modules.plugin.configureAuditRequestContext
import com.mozgobolt.core.modules.plugin.configureCallId
import com.mozgobolt.core.modules.plugin.configureCallLogging
import com.mozgobolt.core.modules.plugin.configureContentNegotiation
import com.mozgobolt.core.modules.plugin.configureCors
import com.mozgobolt.core.modules.plugin.configureDefaultHeaders
import com.mozgobolt.core.modules.plugin.configureEarlyDataGuard
import com.mozgobolt.core.modules.plugin.configureForwardedHeaders
import com.mozgobolt.core.modules.plugin.configureGlobalBodyLimit
import com.mozgobolt.core.modules.plugin.configureHttpRequestLifecycle
import com.mozgobolt.core.modules.plugin.configureRateLimit
import com.mozgobolt.core.modules.plugin.configureRequestTimeout
import com.mozgobolt.core.modules.plugin.configureRequestValidation
import com.mozgobolt.core.modules.plugin.configureSecurity
import com.mozgobolt.core.modules.plugin.configureSse
import com.mozgobolt.core.modules.plugin.configureStatusPages
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.plugins.autohead.AutoHeadResponse
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.resources.Resources
import io.ktor.server.testing.ApplicationTestBuilder
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.time.toKotlinDuration

const val TEST_JWT_SECRET = "http-test-secret"
const val TEST_JWT_ISSUER = "http-test-issuer"
const val TEST_JWT_AUDIENCE = "http-test-audience"

private fun testJwtTokenManager(clock: Clock = Clock.systemUTC()): JwtTokenManager =
    JwtTokenManager(
        secret = TEST_JWT_SECRET,
        audience = TEST_JWT_AUDIENCE,
        issuer = TEST_JWT_ISSUER,
        clock = clock,
    )

fun testTokenManager(): TokenManager = testJwtTokenManager()

fun testPaginationCursorCodec(): PaginationCursorCodec =
    AesGcmPaginationCursorCodec(masterSecret = "${UUID.randomUUID()}-${UUID.randomUUID()}")

fun testAccessTokenSessionValidator(databaseTime: () -> Instant = Instant::now): AccessTokenSessionValidator =
    AccessTokenSessionValidator { _, _, expiresAt ->
        val now = databaseTime()
        if (expiresAt.isAfter(now)) Duration.between(now, expiresAt).toKotlinDuration() else null
    }

fun testAccessTokenFor(
    userId: Long,
    role: String = "BUYER",
    familyId: String = "test-family",
): String = testJwtTokenManager().generateAccessToken(userId, role, familyId, Instant.now())

fun ApplicationTestBuilder.configureTestEnvironment(
    corsAllowedHosts: String = "",
    environmentName: String = "local",
    auditIpHmacKey: String = if (environmentName == "production") UUID.randomUUID().toString() else "",
    liveVehicleAliasKey: String = if (environmentName == "production") UUID.randomUUID().toString() else "",
) {
    environment {
        config =
            MapApplicationConfig(
                "app.cors.allowedHosts" to corsAllowedHosts,
                "ktor.environment" to environmentName,
                "app.security.auditIpHmacKey" to auditIpHmacKey,
                "app.security.liveVehicleAliasKey" to liveVehicleAliasKey,
            )
    }
}

fun Application.installTestModules(
    prometheusMetrics: PrometheusMetrics = PrometheusMetrics(enabled = false),
    accessTokenSessionValidator: AccessTokenSessionValidator = testAccessTokenSessionValidator(),
    tokenManager: JwtTokenManager = testJwtTokenManager(),
    dpopVerifier: DpopVerifier = DpopProofVerifier(InMemoryDpopReplayCache()),
    isDpopRequired: Boolean = false,
) {
    install(Resources)
    install(AutoHeadResponse)
    configureDefaultHeaders()
    configureForwardedHeaders()
    configureCors()
    configureGlobalBodyLimit()
    configureSse()
    configureRequestTimeout()
    dependencies {
        provide<TokenManager> { tokenManager }
        provide<JWTVerifier> { tokenManager.accessTokenVerifier }
        provide<AccessTokenSessionValidator> { accessTokenSessionValidator }
        provide<PrometheusMetrics> { prometheusMetrics }
    }
    configureSecurity(
        accessTokenVerifier = tokenManager.accessTokenVerifier,
        accessTokenSessionValidator = accessTokenSessionValidator,
        dpopVerifier = dpopVerifier,
        isDpopRequired = isDpopRequired,
    )
    configureContentNegotiation()
    configureRateLimit(LocalRateLimitBackend())
    configureCallId()
    configureAuditRequestContext()
    configureEarlyDataGuard()
    configureCallLogging()
    configureRequestValidation()
    configureStatusPages()
    configureHttpRequestLifecycle()
}
