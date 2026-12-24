/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.idempotency

import com.mozgobolt.core.modules.plugin.sourceIpRateLimitKey
import com.mozgobolt.core.routing.dto.response.PROBLEM_RESPONSE_SENT_ATTRIBUTE
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.core.utility.functions.runSyncCatching
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.PathSegmentConstantRouteSelector
import io.ktor.server.routing.PathSegmentOptionalParameterRouteSelector
import io.ktor.server.routing.PathSegmentParameterRouteSelector
import io.ktor.server.routing.PathSegmentTailcardRouteSelector
import io.ktor.server.routing.PathSegmentWildcardRouteSelector
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.RoutingNode
import kotlinx.serialization.json.Json

const val IDEMPOTENCY_KEY_HEADER = "Idempotency-Key"
private const val MISSING_IDEMPOTENCY_KEY = "MISSING_IDEMPOTENCY_KEY"
private const val INVALID_IDEMPOTENCY_KEY = "INVALID_IDEMPOTENCY_KEY"
private const val ANON_PRINCIPAL_SCOPE_PREFIX = "anon:"
private const val PRINCIPAL_SCOPE_MAX_LENGTH = 128
private const val MAX_KEY_LENGTH = 64
private val KEY_PATTERN = Regex("^[a-zA-Z0-9\\-_]+\\z")
private val logger = KotlinLogging.logger {}

data class IdempotentResult(
    val statusCode: HttpStatusCode,
    val body: String,
    val afterCommitBestEffort: (suspend () -> Unit)? = null,
    /** Set false only for retryable failures with no business mutation or post-commit action. */
    val shouldCacheResponse: Boolean = true,
    val responseHeaders: Map<String, String> = emptyMap(),
) {
    init {
        require(shouldCacheResponse || afterCommitBestEffort == null) {
            "A non-cacheable idempotent result cannot schedule a post-commit action"
        }
    }
}

private sealed interface KeyResolutionResult {
    data object Stop : KeyResolutionResult

    data object Bypass : KeyResolutionResult

    data class Scoped(
        val key: String,
    ) : KeyResolutionResult
}

/**
 * Applies scoped request-key deduplication to [handler]. When [IDEMPOTENCY_KEY_HEADER] is
 * supplied, [requestFingerprint] must be nonblank and include every request value that can affect
 * the result. When [shouldRequireKey] is true, omitting the header returns `400 MISSING_IDEMPOTENCY_KEY`.
 */
suspend fun RoutingContext.idempotent(
    store: IdempotencyStore,
    requestFingerprint: String,
    shouldRequireKey: Boolean = false,
    handler: suspend RoutingContext.() -> IdempotentResult,
) {
    when (val resolution = resolveIdempotencyKeyOrRespond(shouldRequireKey)) {
        is KeyResolutionResult.Stop -> {
            return
        }

        is KeyResolutionResult.Bypass -> {
            respondIdempotentResult(handler())
        }

        is KeyResolutionResult.Scoped -> {
            val scope = buildIdempotencyScope(store, resolution.key)
            val fingerprintHash = store.hashFingerprint(requestFingerprint)
            respondIdempotencyExecution(store.execute(scope, fingerprintHash) { handler() })
        }
    }
}

/**
 * Runs expensive or external preparation before opening the idempotency transaction.
 * The stored result and the handler's database mutation remain atomic; a cached replay
 * skips [prepare], and [execute] repeats the key check after preparation to close races.
 * When [IDEMPOTENCY_KEY_HEADER] is supplied, [requestFingerprint] must be nonblank and
 * cover all request values that can affect the result.
 */
suspend fun <T> RoutingContext.idempotentPrepared(
    store: IdempotencyStore,
    requestFingerprint: String,
    prepare: suspend RoutingContext.() -> T,
    shouldRequireKey: Boolean = false,
    handler: suspend RoutingContext.(T) -> IdempotentResult,
) {
    when (val resolution = resolveIdempotencyKeyOrRespond(shouldRequireKey)) {
        is KeyResolutionResult.Stop -> {
            return
        }

        is KeyResolutionResult.Bypass -> {
            respondIdempotentResult(handler(prepare()))
        }

        is KeyResolutionResult.Scoped -> {
            val scope = buildIdempotencyScope(store, resolution.key)
            val fingerprintHash = store.hashFingerprint(requestFingerprint)
            respondIdempotencyExecution(
                store.executePrepared(
                    scope = scope,
                    fingerprint = fingerprintHash,
                    prepare = { prepare() },
                    handler = { prepared -> handler(prepared) },
                ),
            )
        }
    }
}

inline fun <reified T> idempotentResult(
    statusCode: HttpStatusCode,
    body: T,
    noinline afterCommitBestEffort: (suspend () -> Unit)? = null,
    shouldCacheResponse: Boolean = true,
    responseHeaders: Map<String, String> = emptyMap(),
): IdempotentResult =
    IdempotentResult(
        statusCode = statusCode,
        body = Json.encodeToString(body),
        afterCommitBestEffort = afterCommitBestEffort,
        shouldCacheResponse = shouldCacheResponse,
        responseHeaders = responseHeaders,
    )

private suspend fun RoutingContext.resolveIdempotencyKeyOrRespond(shouldRequireKey: Boolean): KeyResolutionResult {
    val allValues = call.request.headers.getAll(IDEMPOTENCY_KEY_HEADER)
    if (allValues == null) {
        return if (shouldRequireKey) {
            call.respondProblem(status = HttpStatusCode.BadRequest, code = MISSING_IDEMPOTENCY_KEY)
            KeyResolutionResult.Stop
        } else {
            KeyResolutionResult.Bypass
        }
    }

    val validKey = validIdempotencyKeyOrNull(allValues)
    return if (validKey != null) {
        KeyResolutionResult.Scoped(validKey)
    } else {
        call.respondProblem(status = HttpStatusCode.BadRequest, code = INVALID_IDEMPOTENCY_KEY)
        KeyResolutionResult.Stop
    }
}

internal fun validIdempotencyKeyOrNull(allValues: List<String>): String? {
    val rawKey = allValues.singleOrNull() ?: return null
    return rawKey.takeIf { it.length <= MAX_KEY_LENGTH && KEY_PATTERN.matches(it) }
}

private fun RoutingContext.buildIdempotencyScope(
    store: IdempotencyStore,
    key: String,
): IdempotencyScope {
    val userId = call.currentUserIdOrNull()
    val principalScope =
        if (userId != null) {
            userPrincipalScope(userId)
        } else {
            val hashedIp = store.hashAnonPrincipal(call.sourceIpRateLimitKey())
            "$ANON_PRINCIPAL_SCOPE_PREFIX$hashedIp".take(PRINCIPAL_SCOPE_MAX_LENGTH)
        }
    return IdempotencyScope(
        principalScope = principalScope,
        httpMethod = call.request.httpMethod.value,
        routeTemplate = resolveRouteTemplate(),
        key = key,
    )
}

private fun RoutingContext.resolveRouteTemplate(): String {
    val segments = ArrayDeque<String>()
    var node: RoutingNode? = call.route
    while (node != null) {
        node.selector.toPathSegmentOrNull()?.let(segments::addFirst)
        node = node.parent
    }
    return if (segments.isEmpty()) {
        call.request.path().ifBlank { "/" }
    } else {
        segments.joinToString(separator = "/", prefix = "/")
    }
}

private fun RouteSelector.toPathSegmentOrNull(): String? =
    when (this) {
        is PathSegmentConstantRouteSelector -> value
        is PathSegmentParameterRouteSelector -> "{$name}"
        is PathSegmentOptionalParameterRouteSelector -> "{$name?}"
        is PathSegmentWildcardRouteSelector -> "*"
        is PathSegmentTailcardRouteSelector -> if (name.isEmpty()) "{...}" else "{$name...}"
        else -> null
    }

private suspend fun RoutingContext.respondIdempotencyExecution(execution: IdempotencyExecution) {
    when (execution) {
        is IdempotencyExecution.Completed -> {
            respondIdempotentResult(execution.result, wasReplayed = execution.wasReplayed)
        }

        is IdempotencyExecution.Rejected -> {
            execution.retryAfterSeconds?.let { seconds ->
                call.response.header(HttpHeaders.RetryAfter, seconds.toString())
            }
            call.respondProblem(
                status = HttpStatusCode.fromValue(execution.statusCode),
                code = execution.error,
            )
        }
    }
}

private suspend fun RoutingContext.respondIdempotentResult(
    result: IdempotentResult,
    wasReplayed: Boolean = false,
) {
    if (wasReplayed) call.response.header("X-Idempotency-Replayed", "true")
    val contentTypeHeader =
        result.responseHeaders.entries
            .firstOrNull { (name, _) -> name.equals(HttpHeaders.ContentType, ignoreCase = true) }
            ?.value
    val responseContentType =
        contentTypeHeader?.let { raw ->
            runSyncCatching { ContentType.parse(raw) }
                .onError { logger.warn { "Malformed stored idempotency Content-Type header; falling back to JSON" } }
                .getOrNull()
        } ?: ContentType.Application.Json.withCharset(Charsets.UTF_8)
    result.responseHeaders
        .filterKeys { name -> !name.equals(HttpHeaders.ContentType, ignoreCase = true) }
        .forEach { (name, value) -> call.response.header(name, value) }
    result.runAfterCommitBestEffort()
    if (responseContentType.match(ContentType.Application.ProblemJson)) {
        call.attributes.put(PROBLEM_RESPONSE_SENT_ATTRIBUTE, true)
    }
    if (result.body.isEmpty()) {
        call.respond(result.statusCode)
    } else {
        call.respondText(
            text = result.body,
            contentType = responseContentType,
            status = result.statusCode,
        )
    }
}

private suspend fun IdempotentResult.runAfterCommitBestEffort() {
    afterCommitBestEffort?.let { action ->
        runSuspendCatching { action() }
            .onError { failure ->
                logger.error {
                    "Idempotent post-commit action failed (${failure.javaClass.simpleName})"
                }
            }
    }
}
