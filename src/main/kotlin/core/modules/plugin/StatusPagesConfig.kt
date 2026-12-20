/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.data.ratelimit.RateLimitStoreUnavailableException
import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.routing.dto.response.PROBLEM_RESPONSE_SENT_ATTRIBUTE
import com.mozgobolt.core.routing.dto.response.ProblemFieldError
import com.mozgobolt.core.routing.dto.response.respondInternalServerErrorProblem
import com.mozgobolt.core.routing.dto.response.respondProblem
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.CannotTransformContentToTypeException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.UnsupportedMediaTypeException
import io.ktor.server.plugins.requestvalidation.RequestValidationException
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.plugins.statuspages.StatusPagesConfig
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

private val logger = KotlinLogging.logger {}

fun Application.configureStatusPages() {
    install(StatusPages) {
        configureStatusHandlers()
        configureExceptionHandlers()
    }
}

private fun StatusPagesConfig.configureStatusHandlers() {
    status(HttpStatusCode.TooManyRequests) { call, status -> respondRateLimited(call, status) }

    status(HttpStatusCode.MethodNotAllowed) { call, _ ->
        val allowHeader = resolveAllowHeader(call)
        if (allowHeader.isNotEmpty()) {
            call.response.headers.append(HttpHeaders.Allow, allowHeader)
        }
        call.respondProblem(
            status = HttpStatusCode.MethodNotAllowed,
            code = "METHOD_NOT_ALLOWED",
            detail = "HTTP method is not allowed for this resource",
        )
    }

    status(HttpStatusCode.NotFound) { call, _ ->
        val isAlreadyProblemJson =
            call.attributes.getOrNull(PROBLEM_RESPONSE_SENT_ATTRIBUTE) == true ||
                call.response.headers[HttpHeaders.ContentType]?.startsWith("application/problem+json") == true
        if (!isAlreadyProblemJson) {
            call.respondProblem(
                status = HttpStatusCode.NotFound,
                code = "NOT_FOUND",
                detail = "The requested API resource was not found",
            )
        }
    }

    status(HttpStatusCode.NotAcceptable) { call, _ ->
        call.respondProblem(
            status = HttpStatusCode.NotAcceptable,
            code = "NOT_ACCEPTABLE",
            detail = "Requested media type is not supported",
        )
    }
}

private fun StatusPagesConfig.configureExceptionHandlers() {
    exception<RateLimitStoreUnavailableException> { call, _ ->
        call.response.headers.append(HttpHeaders.RetryAfter, "5")
        call.respondProblem(
            status = HttpStatusCode.ServiceUnavailable,
            code = "RATE_LIMIT_STORE_UNAVAILABLE",
            detail = "Rate limiting is temporarily unavailable",
        )
    }

    exception<RequestValidationException> { call, cause ->
        respondValidationProblem(call = call, cause = cause)
    }

    exception<TimeoutCancellationException> { call, _ ->
        val request = call.request
        val method = request.local.method.value
        val path = request.path()
        logger.warn { "Request timed out: $method $path" }
        call.respondProblem(
            status = HttpStatusCode.GatewayTimeout,
            code = "REQUEST_TIMEOUT",
            detail = "The server took too long to process this request",
        )
    }

    exception<PayloadTooLargeException> { call, _ ->
        call.respondPayloadTooLarge()
    }

    exception<UnsupportedMediaTypeException> { call, _ ->
        respondUnsupportedMediaType(call)
    }

    exception<CannotTransformContentToTypeException> { call, _ ->
        respondUnsupportedMediaType(call)
    }

    exception<BadRequestException> { call, cause ->
        respondRequestBodyFailure(
            call = call,
            cause = cause,
            code = "MALFORMED_REQUEST",
            detail = "The request could not be understood",
            logMessage = "Bad request",
        )
    }

    exception<ContentTransformationException> { call, cause ->
        respondRequestBodyFailure(
            call = call,
            cause = cause,
            code = "INVALID_BODY",
            detail = "The request body is missing or malformed",
            logMessage = "Invalid request body",
        )
    }

    exception<Throwable> { call, cause ->
        if (cause is CancellationException) throw cause
        logger.error(cause) { "Unhandled exception" }
        call.respondInternalServerErrorProblem()
    }
}

private const val DEFAULT_RETRY_AFTER_SECONDS = "60"

private suspend fun respondRateLimited(
    call: ApplicationCall,
    status: HttpStatusCode,
) {
    val isAlreadyProblemJson =
        call.attributes.getOrNull(PROBLEM_RESPONSE_SENT_ATTRIBUTE) == true ||
            call.response.headers[HttpHeaders.ContentType]?.startsWith("application/problem+json") == true
    if (isAlreadyProblemJson) return
    if (call.response.headers[HttpHeaders.RetryAfter] == null) {
        call.response.headers.append(HttpHeaders.RetryAfter, DEFAULT_RETRY_AFTER_SECONDS)
    }
    appendIetfRateLimitHeaders(call)
    call.respondProblem(
        status = status,
        code = "RATE_LIMITED",
        detail = "Too many requests; try again later",
    )
}

private suspend fun respondUnsupportedMediaType(call: ApplicationCall) {
    val acceptHeader =
        when (call.request.httpMethod) {
            HttpMethod.Post -> {
                val acceptPost =
                    if (call.request.path().endsWith("/picture")) {
                        "multipart/form-data"
                    } else {
                        "application/json"
                    }
                "Accept-Post" to acceptPost
            }

            HttpMethod.Patch -> {
                "Accept-Patch" to "application/json, application/merge-patch+json"
            }

            else -> {
                null
            }
        }
    if (acceptHeader != null) {
        call.response.headers.append(acceptHeader.first, acceptHeader.second)
    }
    call.respondProblem(
        status = HttpStatusCode.UnsupportedMediaType,
        code = "UNSUPPORTED_MEDIA_TYPE",
        detail = "Unsupported Content-Type header",
    )
}

private suspend fun respondValidationProblem(
    call: ApplicationCall,
    cause: RequestValidationException,
) {
    logger.warn { "Request validation failed" }
    val validatedIssues =
        (cause.value as? ValidatedRequest)
            ?.validateIssues()
            .orEmpty()
    val fieldErrors =
        if (validatedIssues.isNotEmpty()) {
            validatedIssues.map { issue ->
                ProblemFieldError(
                    pointer = issue.pointer,
                    code = issue.code,
                    detail = issue.detail,
                )
            }
        } else {
            cause.reasons.map { reason ->
                ProblemFieldError(
                    pointer = "",
                    code = ValidationCodes.INVALID_VALUE,
                    detail = reason,
                )
            }
        }
    call.respondProblem(
        status = HttpStatusCode.BadRequest,
        code = "VALIDATION_FAILED",
        detail = "Request validation failed",
        errors = fieldErrors,
    )
}

private suspend fun respondRequestBodyFailure(
    call: ApplicationCall,
    cause: Throwable,
    code: String,
    detail: String,
    logMessage: String,
) {
    if (cause.containsPayloadTooLarge()) {
        call.respondPayloadTooLarge()
    } else {
        logger.warn { logMessage }
        call.respondProblem(status = HttpStatusCode.BadRequest, code = code, detail = detail)
    }
}

private fun Throwable.containsPayloadTooLarge(): Boolean =
    generateSequence(this) { it.cause }.any { it is PayloadTooLargeException }
