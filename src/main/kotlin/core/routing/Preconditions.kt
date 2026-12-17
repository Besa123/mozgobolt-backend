/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.routing

import com.mozgobolt.core.routing.dto.response.respondProblem
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond

private const val PRECONDITION_REQUIRED_CODE = "PRECONDITION_REQUIRED"
private const val PRECONDITION_FAILED_CODE = "PRECONDITION_FAILED"
private const val MISSING_IF_MATCH_DETAIL = "Missing required If-Match header"
private const val INVALID_IF_MATCH_DETAIL = "If-Match must supply a strong quoted version ETag"
private val STRONG_VERSION_ETAG_REGEX = Regex("""^"v([1-9][0-9]*)"\z""")

/** Parsed result of an `If-Match` header for strong versioned ETags. */
sealed interface IfMatchParseResult {
    /** No `If-Match` header was supplied (or all values were blank). */
    data object Missing : IfMatchParseResult

    /** `If-Match` was supplied, but was not a single valid strong version ETag. */
    data object Invalid : IfMatchParseResult

    /** `If-Match` matched a strictly positive version ETag. */
    data class Matched(
        val expectedVersion: Long,
    ) : IfMatchParseResult
}

/** Formats [version] (`>= 1`) as a strong quoted ETag such as `"v1"`. */
fun strongVersionEtag(version: Long): String {
    require(version >= 1L) { "Version must be at least 1, got $version" }
    return "\"v$version\""
}

/** Sets the response `ETag` header to the strong quoted version ETag for [version]. */
fun ApplicationCall.setVersionEtag(version: Long) {
    response.header(HttpHeaders.ETag, strongVersionEtag(version))
}

/** Parses `If-Match` header values expecting a single strong quoted version ETag (`"v<n>"`). */
fun parseIfMatchVersion(rawHeaderValues: List<String>?): IfMatchParseResult {
    if (rawHeaderValues == null || rawHeaderValues.all { it.isBlank() }) {
        return IfMatchParseResult.Missing
    }
    val trimmedValue = rawHeaderValues.singleOrNull()?.trim(' ', '\t')
    val match = trimmedValue?.let(STRONG_VERSION_ETAG_REGEX::matchEntire)
    val version = match?.run { groupValues[1].toLongOrNull() }
    return version?.let(IfMatchParseResult::Matched) ?: IfMatchParseResult.Invalid
}

/**
 * Validates the request's `If-Match` header, responding with `428 PRECONDITION_REQUIRED` or
 * `412 PRECONDITION_FAILED` and returning `null` if missing or invalid.
 */
@Suppress("SuspendFunWithCoroutineScopeReceiver")
suspend fun ApplicationCall.requireIfMatchVersionOrRespond(): Long? =
    when (val parsed = parseIfMatchVersion(request.headers.getAll(HttpHeaders.IfMatch))) {
        IfMatchParseResult.Missing -> {
            respondProblem(
                status = HttpStatusCode.PreconditionRequired,
                code = PRECONDITION_REQUIRED_CODE,
                detail = MISSING_IF_MATCH_DETAIL,
            )
            null
        }

        IfMatchParseResult.Invalid -> {
            respondProblem(
                status = HttpStatusCode.PreconditionFailed,
                code = PRECONDITION_FAILED_CODE,
                detail = INVALID_IF_MATCH_DETAIL,
            )
            null
        }

        is IfMatchParseResult.Matched -> {
            parsed.expectedVersion
        }
    }

/**
 * Returns `true` if any `If-None-Match` tag matches `*`, `"v<version>"`, or `W/"v<version>"`
 * per RFC 9110 §13.1.2 weak comparison.
 */
fun ApplicationCall.matchesIfNoneMatch(version: Long): Boolean {
    val rawHeaders = request.headers.getAll(HttpHeaders.IfNoneMatch) ?: return false
    val expectedStrong = strongVersionEtag(version)
    val matchingTags = setOf("*", expectedStrong, "W/$expectedStrong")
    return rawHeaders
        .asSequence()
        .flatMap { header -> header.split(',').asSequence() }
        .map { tag -> tag.trim() }
        .any { tag -> tag in matchingTags }
}

/** Sets `ETag` for [version] and responds with `304 Not Modified`. */
@Suppress("SuspendFunWithCoroutineScopeReceiver")
suspend fun ApplicationCall.respondNotModifiedWithEtag(version: Long) {
    setVersionEtag(version)
    respond(HttpStatusCode.NotModified)
}
