/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.feature.user.domain.UserSessionService
import io.ktor.http.Cookie
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import kotlin.time.Duration.Companion.minutes

const val SESSION_TRANSPORT_HEADER = "X-Auth-Transport"
internal const val COOKIE_TRANSPORT_VALUE = "cookie"
internal const val HOST_REFRESH_COOKIE_NAME = "__Host-refresh_token"
internal const val CSRF_REJECTED_CODE = "CSRF_REJECTED"

private const val DEFAULT_REFRESH_TOKEN_EXPIRATION_MINUTES = 10_080L

internal fun ApplicationCall.isCookieTransportRequested(): Boolean =
    request.headers[SESSION_TRANSPORT_HEADER]?.run {
        trim().equals(COOKIE_TRANSPORT_VALUE, ignoreCase = true)
    } == true

internal fun ApplicationCall.refreshTokenCookieOrNull(): String? =
    request.cookies[HOST_REFRESH_COOKIE_NAME]?.takeIf { it.isNotBlank() }

internal fun ApplicationCall.setRefreshTokenCookie(
    refreshToken: String,
    maxAgeSeconds: Long,
) {
    val boundedMaxAge = maxAgeSeconds.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    response.cookies.append(
        Cookie(
            name = HOST_REFRESH_COOKIE_NAME,
            value = refreshToken,
            maxAge = boundedMaxAge,
            path = "/",
            secure = true,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Strict"),
        ),
    )
}

internal fun ApplicationCall.clearRefreshTokenCookie() {
    response.cookies.append(
        Cookie(
            name = HOST_REFRESH_COOKIE_NAME,
            value = "",
            maxAge = 0,
            path = "/",
            secure = true,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Strict"),
        ),
    )
}

internal suspend fun shouldClearRefreshCookie(
    call: ApplicationCall,
    userSessionService: UserSessionService,
    userId: Long,
    expectedFamilyId: String? = null,
): Boolean {
    val cookieToken = call.refreshTokenCookieOrNull() ?: return call.isCookieTransportRequested()
    val tokenFamilyId = userSessionService.findRefreshTokenFamilyId(userId = userId, rawRefreshToken = cookieToken)
    return if (expectedFamilyId != null) {
        tokenFamilyId == expectedFamilyId
    } else {
        tokenFamilyId != null
    }
}

internal fun Application.configuredRefreshTokenMaxAgeSeconds(): Long {
    val minutes =
        environment.config
            .propertyOrNull("app.jwt.refreshTokenExpiration")
            ?.run { getString().toLongOrNull() }
            ?: DEFAULT_REFRESH_TOKEN_EXPIRATION_MINUTES
    return minutes.coerceAtLeast(0L).minutes.inWholeSeconds
}
