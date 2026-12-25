/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.domain.security.AuthConstants.CLAIM_USER_ID
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.plugins.callid.callIdMdc
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.calllogging.processingTimeMillis
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import org.slf4j.event.Level

private const val UNMATCHED_PATH = "/<unmatched>"

fun Application.configureCallLogging() {
    install(CallLogging) {
        level = Level.INFO

        filter { call ->
            val path = call.request.path()
            !path.startsWith("/favicon")
        }

        format { call -> formatAccessLogLine(call) }

        callIdMdc("requestId")

        mdc("userId") { call ->
            call.authenticatedUserId()?.toString()
        }

        mdc("method") { call ->
            call.request.httpMethod.value
        }

        mdc("path") { call ->
            if (call.response.status() == HttpStatusCode.NotFound) {
                UNMATCHED_PATH
            } else {
                sanitizeLoggedPath(call.request.path())
            }
        }
    }
}

internal fun formatAccessLogLine(call: ApplicationCall): String {
    val status = call.response.status()
    val method = call.request.httpMethod.value
    val path =
        if (status == HttpStatusCode.NotFound) {
            UNMATCHED_PATH
        } else {
            sanitizeLoggedPath(call.request.path())
        }
    val duration = call.processingTimeMillis()
    val size = call.response.headers["Content-Length"] ?: "?"
    val statusLabel = status?.toString() ?: "unknown"
    val userSegment = call.authenticatedUserId()?.let { userId -> " | userId=$userId" }.orEmpty()
    return "$statusLabel | $method $path | ${duration}ms | ${size}B$userSegment"
}

internal fun sanitizeLoggedPath(rawPath: String): String =
    rawPath.filterNot { ch -> ch.isISOControl() || ch == '\u2028' || ch == '\u2029' }

private fun ApplicationCall.authenticatedUserId(): Long? =
    principal<JWTPrincipal>()?.run { payload.getClaim(CLAIM_USER_ID).asLong() }
