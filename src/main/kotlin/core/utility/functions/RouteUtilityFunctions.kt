/*
 * SPDX-License-Identifier: Apache-2.0
 */

@file:Suppress("UnusedImports")

package com.mozgobolt.core.utility.functions

import com.mozgobolt.core.domain.security.AuthConstants
import com.mozgobolt.core.domain.security.AuthConstants.CLAIM_TOKEN_FAMILY_ID
import com.mozgobolt.core.domain.security.AuthConstants.PROTECT_ENDPOINT_JWT
import com.mozgobolt.core.modules.plugin.API_LIMIT
import com.mozgobolt.core.modules.plugin.AUTH_LIMIT
import com.mozgobolt.core.routing.dto.response.respondProblem
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.header
import io.ktor.server.routing.Route
import java.time.Instant

/** HTTP header carrying the device installation identifier. */
const val DEVICE_ID_HEADER = "X-Device-Id"
private const val MAX_DEVICE_ID_LENGTH = 300

/** Responds with the project's standard machine-readable authentication error envelope. */
@Suppress("SuspendFunWithCoroutineScopeReceiver")
suspend fun ApplicationCall.respondUnauthorized() {
    respondProblem(status = HttpStatusCode.Unauthorized, code = "UNAUTHORIZED")
}

/** Pure parser for strictly positive (`> 0L`) canonical decimal [Long] identifiers. */
fun parsePositiveLongOrNull(raw: String?): Long? {
    if (raw.isNullOrEmpty() || raw[0] !in '1'..'9') return null
    return if (raw.all { it in '0'..'9' }) raw.toLongOrNull() else null
}

/**
 * Extracts and validates a strictly positive (`> 0L`) [Long] path parameter [name], responding
 * with `400 Bad Request` and [errorCode] when absent, malformed, or non-positive.
 */
@Suppress("SuspendFunWithCoroutineScopeReceiver")
suspend fun ApplicationCall.requirePositiveLongParam(
    name: String,
    errorCode: String = "INVALID_PARAMETER",
): Long? {
    val parsed = parsePositiveLongOrNull(parameters[name])
    if (parsed == null) {
        respondProblem(status = HttpStatusCode.BadRequest, code = errorCode)
    }
    return parsed
}

/** Returns the authenticated user's identifier from the JWT principal. */
fun ApplicationCall.currentUserIdOrNull(): Long? =
    principal<JWTPrincipal>()?.run { payload.getClaim(AuthConstants.CLAIM_USER_ID)?.asLong() }

/** Returns the authenticated refresh-token family identifier, if present. */
fun ApplicationCall.currentTokenFamilyIdOrNull(): String? =
    principal<JWTPrincipal>()?.run {
        payload.getClaim(CLAIM_TOKEN_FAMILY_ID).asString()?.takeIf(String::isNotBlank)
    }

/** Returns the authenticated JWT's expiry, if present. */
fun ApplicationCall.currentJwtExpiresAtOrNull(): Instant? = principal<JWTPrincipal>()?.run { expiresAt?.toInstant() }

/** Returns the authenticated user's role claim, if present. */
fun ApplicationCall.currentUserRoleOrNull(): String? =
    principal<JWTPrincipal>()?.run { payload.getClaim(AuthConstants.CLAIM_USER_ROLE)?.asString() }

/** Result of parsing and validating the `X-Device-Id` request header. */
sealed interface DeviceIdHeaderResult {
    /** The optional `X-Device-Id` header was absent or valid; [value] is the normalized value. */
    data class Valid(
        /** The normalized device identifier, or `null` when the header was absent. */
        val value: String?,
    ) : DeviceIdHeaderResult

    /** The header was present but malformed (too long or contains control characters). */
    data object Invalid : DeviceIdHeaderResult
}

/** Validates and normalizes an optional raw `X-Device-Id` header value. */
fun parseDeviceIdValue(raw: String?): DeviceIdHeaderResult {
    val trimmed = raw?.trim(' ', '\t').orEmpty()
    return when {
        trimmed.isEmpty() -> DeviceIdHeaderResult.Valid(null)
        trimmed.length > MAX_DEVICE_ID_LENGTH || trimmed.any { it.isISOControl() } -> DeviceIdHeaderResult.Invalid
        else -> DeviceIdHeaderResult.Valid(trimmed)
    }
}

/** Validates and normalizes the optional `X-Device-Id` header. */
fun ApplicationCall.parseDeviceIdHeader(): DeviceIdHeaderResult = parseDeviceIdValue(request.header(DEVICE_ID_HEADER))

/** Installs JWT authentication and the named API rate limit around [build]. */
fun Route.protectedApi(
    limitName: String = API_LIMIT,
    build: Route.() -> Unit,
) {
    authenticate(PROTECT_ENDPOINT_JWT) {
        rateLimit(RateLimitName(limitName)) {
            build()
        }
    }
}

/** Installs the named public rate limit around [build] without JWT authentication. */
fun Route.publicRateLimitedApi(
    limitName: String = AUTH_LIMIT,
    build: Route.() -> Unit,
) {
    rateLimit(RateLimitName(limitName)) {
        build()
    }
}
