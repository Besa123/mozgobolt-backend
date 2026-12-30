/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.utility.functions

import com.mozgobolt.core.domain.security.AuthConstants.PROTECT_ENDPOINT_JWT
import com.mozgobolt.core.modules.plugin.API_LIMIT
import com.mozgobolt.core.modules.plugin.AUTH_LIMIT
import com.mozgobolt.core.routing.dto.response.respondProblem
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.request.header
import io.ktor.server.routing.Route

/** HTTP header carrying the device installation identifier. */
const val DEVICE_ID_HEADER = "X-Device-Id"
private const val MAX_DEVICE_ID_LENGTH = 300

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
