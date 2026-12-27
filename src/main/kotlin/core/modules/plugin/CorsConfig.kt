/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.data.idempotency.IDEMPOTENCY_KEY_HEADER
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.appEnvironment
import com.mozgobolt.core.modules.hosts
import com.mozgobolt.core.utility.functions.DEVICE_ID_HEADER
import com.mozgobolt.feature.user.routing.SESSION_TRANSPORT_HEADER
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.config.property
import io.ktor.server.plugins.cors.routing.CORS
import kotlin.time.Duration.Companion.hours

private val CORS_MAX_AGE_SECONDS = 1.hours

fun Application.configureCors() {
    val corsConfig: AppConfig.Cors = property("app.cors")
    val appEnv = appEnvironment()

    install(CORS) {
        corsConfig.hosts().forEach { host ->
            allowHost(host, schemes = listOf("https"))
        }

        if (appEnv.isLocalOrTest) {
            allowHost("localhost:3000")
            allowHost("localhost:5173")
            allowHost("127.0.0.1:3000")
            allowHost("127.0.0.1:5173")
        }

        allowHeader(HttpHeaders.Authorization)
        allowHeader("DPoP")
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Accept)
        allowHeader(HttpHeaders.IfMatch)
        allowHeader(HttpHeaders.IfNoneMatch)
        allowHeader(IDEMPOTENCY_KEY_HEADER)
        allowHeader(DEVICE_ID_HEADER)
        allowHeader(SESSION_TRANSPORT_HEADER)
        allowHeader(HttpHeaders.XRequestId)
        allowHeader("Last-Event-ID")
        allowHeader(HttpHeaders.CacheControl)

        exposeHeader(HttpHeaders.XRequestId)
        exposeHeader(HttpHeaders.ETag)
        exposeHeader(HttpHeaders.Location)
        exposeHeader("RateLimit")
        exposeHeader("RateLimit-Policy")
        exposeHeader(HttpHeaders.RetryAfter)
        exposeHeader("X-Idempotency-Replayed")
        exposeHeader(HttpHeaders.ContentDisposition)
        exposeHeader(HttpHeaders.Allow)
        exposeHeader("Accept-Post")
        exposeHeader("Accept-Patch")
        exposeHeader(HttpHeaders.WWWAuthenticate)
        exposeHeader(DEPRECATION_HEADER)
        exposeHeader(SUNSET_HEADER)
        exposeHeader(HttpHeaders.Link)

        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Patch)

        allowCredentials = true
        maxAgeInSeconds = CORS_MAX_AGE_SECONDS.inWholeSeconds
    }
}
