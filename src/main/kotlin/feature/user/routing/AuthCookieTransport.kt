/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.modules.appEnvironment
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import java.net.URI
import java.util.Locale
import kotlin.time.Duration.Companion.minutes

const val SESSION_TRANSPORT_HEADER = "X-Auth-Transport"
internal const val COOKIE_TRANSPORT_VALUE = "cookie"
internal const val HOST_REFRESH_COOKIE_NAME = "__Host-refresh_token"
internal const val CSRF_REJECTED_CODE = "CSRF_REJECTED"

private const val DEFAULT_REFRESH_TOKEN_EXPIRATION_MINUTES = 10_080L
private const val SAME_ORIGIN_FETCH_VALUE = "same-origin"
private const val HTTP_DEFAULT_PORT = 80
private const val HTTPS_DEFAULT_PORT = 443
private val LOCAL_LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1")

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

internal fun ApplicationCall.isValidSameOriginForCookieAuth(allowedOrigins: Set<String>): Boolean {
    val secFetchSite =
        request.headers["Sec-Fetch-Site"]?.run {
            trim().lowercase(Locale.ROOT).takeIf(String::isNotEmpty)
        }
    val originHeader =
        request.headers[HttpHeaders.Origin]?.run {
            trim().takeIf(String::isNotEmpty)
        }
    val isLocalOrTest = application.appEnvironment().isLocalOrTest
    return when {
        secFetchSite != null && secFetchSite != SAME_ORIGIN_FETCH_VALUE -> false
        originHeader == null -> secFetchSite != null
        else -> isAllowedOriginHeader(originHeader, allowedOrigins, isLocalOrTest)
    }
}

private fun ApplicationCall.isAllowedOriginHeader(
    originHeader: String,
    allowedOrigins: Set<String>,
    isLocalOrTest: Boolean,
): Boolean {
    val originUri = parseOriginUri(originHeader, allowHttp = isLocalOrTest) ?: return false
    val normalizedAllowed =
        allowedOrigins
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter(String::isNotEmpty)
            .toSet()
    return if (normalizedAllowed.isNotEmpty()) {
        normalizedAllowed.any { rawEntry -> matchesAllowedEntry(originUri, rawEntry) }
    } else {
        isLocalOrTest && matchesLocalOrigin(originUri, request.headers[HttpHeaders.Host])
    }
}

private const val HTTPS_SCHEME = "https"
private const val HTTP_SCHEME = "http"

private data class NormalizedOrigin(
    val scheme: String,
    val host: String,
    val port: Int,
) {
    companion object {
        fun parseUri(raw: String): URI? =
            try {
                URI.create(raw)
            } catch (_: IllegalArgumentException) {
                null
            }

        fun from(uri: URI): NormalizedOrigin? {
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            val host = uri.host?.run { lowercase(Locale.ROOT).takeIf(String::isNotBlank) } ?: return null
            val defaultPort = if (scheme == HTTPS_SCHEME) HTTPS_DEFAULT_PORT else HTTP_DEFAULT_PORT
            val effectivePort = if (uri.port > 0) uri.port else defaultPort
            return NormalizedOrigin(scheme = scheme, host = host, port = effectivePort)
        }
    }
}

private fun parseOriginUri(
    rawOrigin: String,
    allowHttp: Boolean,
): URI? {
    val uri = NormalizedOrigin.parseUri(rawOrigin) ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    val isAllowedScheme = scheme == HTTPS_SCHEME || (allowHttp && scheme == HTTP_SCHEME)
    val hasValidAuthority = !uri.host.isNullOrBlank() && uri.userInfo == null
    val hasNoPathOrQuery = uri.rawPath.isNullOrEmpty() && uri.rawQuery == null && uri.rawFragment == null
    return uri.takeIf { isAllowedScheme && hasValidAuthority && hasNoPathOrQuery }
}

private fun matchesAllowedEntry(
    originUri: URI,
    rawEntry: String,
): Boolean {
    val origin = NormalizedOrigin.from(originUri) ?: return false
    val hasExplicitScheme = "://" in rawEntry
    val entryUri =
        NormalizedOrigin.parseUri(if (hasExplicitScheme) rawEntry else "${origin.scheme}://$rawEntry")
            ?: return false
    val entry = NormalizedOrigin.from(entryUri) ?: return false
    val isSchemeMatch = !hasExplicitScheme || origin.scheme == entry.scheme
    return isSchemeMatch && origin.host == entry.host && origin.port == entry.port
}

private fun matchesLocalOrigin(
    originUri: URI,
    requestHostHeader: String?,
): Boolean {
    val origin = NormalizedOrigin.from(originUri) ?: return false
    val trimmedHeader = requestHostHeader?.trim().orEmpty()
    val hostUri = if (trimmedHeader.isNotEmpty()) NormalizedOrigin.parseUri("$HTTP_SCHEME://$trimmedHeader") else null
    val requestHost = hostUri?.host?.lowercase(Locale.ROOT)
    val requestPort = hostUri?.port ?: -1
    val defaultPort = if (origin.scheme == HTTPS_SCHEME) HTTPS_DEFAULT_PORT else HTTP_DEFAULT_PORT
    val isHostMatch = origin.host in LOCAL_LOOPBACK_HOSTS || origin.host == requestHost
    val isPortMatch = if (requestPort > 0) origin.port == requestPort else origin.port == defaultPort
    val isLoopbackWithoutPort = origin.host in LOCAL_LOOPBACK_HOSTS && requestPort <= 0
    return isHostMatch && (isLoopbackWithoutPort || isPortMatch)
}

internal fun Application.configuredAllowedOriginHosts(): Set<String> =
    environment.config
        .propertyOrNull("app.cors.allowedHosts")
        ?.getString()
        .orEmpty()
        .split(',')
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter(String::isNotBlank)
        .toSet()

internal fun Application.configuredRefreshTokenMaxAgeSeconds(): Long {
    val minutes =
        environment.config
            .propertyOrNull("app.jwt.refreshTokenExpiration")
            ?.run { getString().toLongOrNull() }
            ?: DEFAULT_REFRESH_TOKEN_EXPIRATION_MINUTES
    return minutes.coerceAtLeast(0L).minutes.inWholeSeconds
}
