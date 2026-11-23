/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.routing.dto.response

import com.mozgobolt.core.data.idempotency.IdempotentResult
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.path
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import io.ktor.util.AttributeKey
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale

val PROBLEM_JSON_CONTENT_TYPE: ContentType = ContentType.Application.ProblemJson.withCharset(Charsets.UTF_8)
const val PROBLEM_JSON_HEADER_VALUE = "application/problem+json; charset=UTF-8"

private const val INTERNAL_SERVER_ERROR_CODE = "INTERNAL_SERVER_ERROR"
private const val INTERNAL_SERVER_ERROR_TITLE = "Internal Server Error"
private const val INTERNAL_SERVER_ERROR_DETAIL = "An unexpected error occurred"

@OptIn(ExperimentalSerializationApi::class)
internal val ProblemJson: Json =
    Json {
        explicitNulls = false
        encodeDefaults = false
    }

/**
 * RFC 9457 Problem Details response body (`application/problem+json; charset=utf-8`).
 * [code] is the stable machine-readable problem identifier; [errors] carries field-level
 * validation failures with RFC 6901 JSON pointers.
 */
@Serializable
data class ProblemDetails(
    val type: String,
    val title: String,
    val status: Int,
    val detail: String? = null,
    val instance: String? = null,
    val code: String,
    val errors: List<ProblemFieldError>? = null,
)

/** Field-level validation failure encoded inside [ProblemDetails.errors]. */
@Serializable
data class ProblemFieldError(
    val pointer: String,
    val code: String,
    val detail: String,
)

fun problemDetails(
    status: HttpStatusCode,
    code: String,
    detail: String? = null,
    instance: String? = null,
    errors: List<ProblemFieldError> = emptyList(),
    title: String = status.description,
): ProblemDetails {
    require(code.isNotBlank()) { "Problem code must not be blank" }
    return ProblemDetails(
        type = "urn:mozgobolt:problem:${code.lowercase(Locale.ROOT).replace('_', '-')}",
        title = title,
        status = status.value,
        detail = detail?.takeIf { it.isNotBlank() },
        instance = instance?.takeIf { it.isNotBlank() },
        code = code,
        errors = errors.takeIf { it.isNotEmpty() },
    )
}

internal val PROBLEM_RESPONSE_SENT_ATTRIBUTE = AttributeKey<Boolean>("problem-response-sent")

@Suppress("SuspendFunWithCoroutineScopeReceiver", "RedundantSuspendModifier")
suspend fun ApplicationCall.respondProblem(
    status: HttpStatusCode,
    code: String,
    detail: String? = null,
    errors: List<ProblemFieldError> = emptyList(),
    title: String = status.description,
) {
    attributes.put(PROBLEM_RESPONSE_SENT_ATTRIBUTE, true)
    val problem =
        problemDetails(
            status = status,
            code = code,
            detail = detail,
            instance = request.path(),
            errors = errors,
            title = title,
        )
    respondText(
        text = ProblemJson.encodeToString(problem),
        contentType = PROBLEM_JSON_CONTENT_TYPE,
        status = status,
    )
}

@Suppress("SuspendFunWithCoroutineScopeReceiver", "RedundantSuspendModifier")
suspend fun ApplicationCall.respondInternalServerErrorProblem() {
    val problem =
        problemDetails(
            status = HttpStatusCode.InternalServerError,
            code = INTERNAL_SERVER_ERROR_CODE,
            detail = INTERNAL_SERVER_ERROR_DETAIL,
            instance = request.path(),
            title = INTERNAL_SERVER_ERROR_TITLE,
        )
    respondText(
        text = ProblemJson.encodeToString(problem),
        contentType = PROBLEM_JSON_CONTENT_TYPE,
        status = HttpStatusCode.InternalServerError,
    )
}

fun RoutingContext.idempotentProblem(
    statusCode: HttpStatusCode,
    code: String,
    detail: String? = null,
    errors: List<ProblemFieldError> = emptyList(),
    shouldCacheResponse: Boolean = true,
    responseHeaders: Map<String, String> = emptyMap(),
): IdempotentResult {
    val problem =
        problemDetails(
            status = statusCode,
            code = code,
            detail = detail,
            instance = call.request.path(),
            errors = errors,
        )
    val mergedHeaders =
        responseHeaders.filterKeys { !it.equals(HttpHeaders.ContentType, ignoreCase = true) } +
            (HttpHeaders.ContentType to PROBLEM_JSON_HEADER_VALUE)
    return IdempotentResult(
        statusCode = statusCode,
        body = ProblemJson.encodeToString(problem),
        shouldCacheResponse = shouldCacheResponse,
        responseHeaders = mergedHeaders,
    )
}
