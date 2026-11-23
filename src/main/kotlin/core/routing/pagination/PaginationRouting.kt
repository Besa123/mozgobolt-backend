/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.routing.pagination

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.DEFAULT_MAX_PAGE_SIZE
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.JoinedAtIdKeysetCursor
import com.mozgobolt.core.domain.pagination.MAX_ALLOWED_PAGE_SIZE
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.pagination.PaginationCursorContext
import com.mozgobolt.core.domain.pagination.PaginationCursorError
import com.mozgobolt.core.domain.pagination.parseIdKeysetCursor
import com.mozgobolt.core.domain.pagination.parseJoinedAtIdKeysetCursor
import com.mozgobolt.core.routing.dto.response.ProblemFieldError
import com.mozgobolt.core.routing.dto.response.respondProblem
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.RoutingContext
import kotlinx.serialization.Serializable

internal const val INVALID_PAGINATION_PARAM_CODE = "INVALID_PAGINATION_PARAM"
internal const val INVALID_CURSOR_CODE = "INVALID_PAGE_TOKEN"
internal const val EXPIRED_CURSOR_CODE = "EXPIRED_PAGE_TOKEN"
private const val MAX_PAGE_SIZE_PARAM = "maxPageSize"
private const val CURSOR_QUERY_PARAM = "pageToken"
private const val MAX_PAGE_SIZE_POINTER = "/maxPageSize"
private const val CURSOR_POINTER = "/pageToken"

/** Standard keyset-paginated envelope `{ "data": [...], "nextPageToken": "..." }`. */
@Serializable
data class PaginatedResponseDto<T>(
    val data: List<T>,
    val nextPageToken: String? = null,
)

/** Validated pagination parameters extracted from query strings. */
data class PaginationQuery<C>(
    val maxPageSize: Int,
    val cursor: C?,
)

/** Validation failure produced when parsing pagination query parameters. */
data class PaginationParamFailure(
    val pointer: String,
    val code: String,
    val detail: String,
)

/** Parses optional `maxPageSize` query parameter values, clamping oversized valid values to 100. */
fun parseMaxPageSize(rawValues: List<String>?): AppResult<Int, PaginationParamFailure> {
    if (rawValues.isNullOrEmpty()) return AppResult.Success(DEFAULT_MAX_PAGE_SIZE)
    if (rawValues.size > 1) {
        return AppResult.Error(
            PaginationParamFailure(
                pointer = MAX_PAGE_SIZE_POINTER,
                code = INVALID_PAGINATION_PARAM_CODE,
                detail = "Duplicate maxPageSize query parameter",
            ),
        )
    }

    val raw = rawValues.single()
    val parsed = raw.toIntOrNull()?.takeIf { raw.trim() == raw && it >= 1 }
    return if (parsed == null) {
        AppResult.Error(
            PaginationParamFailure(
                pointer = MAX_PAGE_SIZE_POINTER,
                code = INVALID_PAGINATION_PARAM_CODE,
                detail = "maxPageSize must be a positive integer",
            ),
        )
    } else {
        AppResult.Success(parsed.coerceAtMost(MAX_ALLOWED_PAGE_SIZE))
    }
}

/** Parses and authenticates optional `pageToken` query parameter values against [context]. */
fun <C> parsePageToken(
    rawValues: List<String>?,
    codec: PaginationCursorCodec,
    context: PaginationCursorContext,
    parsePayload: (String) -> C?,
): AppResult<C?, PaginationParamFailure> =
    when {
        rawValues.isNullOrEmpty() -> {
            AppResult.Success(null)
        }

        rawValues.size > 1 -> {
            AppResult.Error(
                PaginationParamFailure(
                    pointer = CURSOR_POINTER,
                    code = INVALID_CURSOR_CODE,
                    detail = "Duplicate pageToken query parameter",
                ),
            )
        }

        rawValues.single().isBlank() -> {
            AppResult.Error(
                PaginationParamFailure(
                    pointer = CURSOR_POINTER,
                    code = INVALID_CURSOR_CODE,
                    detail = "pageToken must not be blank",
                ),
            )
        }

        else -> {
            decodeCursorPayload(
                rawToken = rawValues.single(),
                codec = codec,
                context = context,
                parsePayload = parsePayload,
            )
        }
    }

private fun <C> decodeCursorPayload(
    rawToken: String,
    codec: PaginationCursorCodec,
    context: PaginationCursorContext,
    parsePayload: (String) -> C?,
): AppResult<C?, PaginationParamFailure> =
    codec.decode(rawToken, context).fold(
        onSuccess = { payload ->
            parsePayload(payload)?.let { AppResult.Success(it) }
                ?: AppResult.Error(
                    PaginationParamFailure(
                        pointer = CURSOR_POINTER,
                        code = INVALID_CURSOR_CODE,
                        detail = "Invalid pageToken",
                    ),
                )
        },
        onError = { error ->
            val failure =
                when (error) {
                    PaginationCursorError.MALFORMED -> {
                        PaginationParamFailure(
                            pointer = CURSOR_POINTER,
                            code = INVALID_CURSOR_CODE,
                            detail = "Invalid pageToken",
                        )
                    }

                    PaginationCursorError.EXPIRED -> {
                        PaginationParamFailure(
                            pointer = CURSOR_POINTER,
                            code = EXPIRED_CURSOR_CODE,
                            detail = "pageToken has expired; restart pagination",
                        )
                    }
                }
            AppResult.Error(failure)
        },
    )

/** Parses `(maxPageSize, pageToken)` for [IdKeysetCursor] endpoints or responds `400 ProblemDetails`. */
suspend fun RoutingContext.parseIdPaginationQueryOrRespond(
    codec: PaginationCursorCodec,
    context: PaginationCursorContext,
): PaginationQuery<IdKeysetCursor>? = parsePaginationQueryOrRespond(codec, context, ::parseIdKeysetCursor)

/** Parses `(maxPageSize, pageToken)` for [JoinedAtIdKeysetCursor] endpoints or responds `400 ProblemDetails`. */
suspend fun RoutingContext.parseJoinedAtIdPaginationQueryOrRespond(
    codec: PaginationCursorCodec,
    context: PaginationCursorContext,
): PaginationQuery<JoinedAtIdKeysetCursor>? =
    parsePaginationQueryOrRespond(codec, context, ::parseJoinedAtIdKeysetCursor)

private suspend fun <C> RoutingContext.parsePaginationQueryOrRespond(
    codec: PaginationCursorCodec,
    context: PaginationCursorContext,
    parsePayload: (String) -> C?,
): PaginationQuery<C>? {
    val maxPageSize =
        when (val sizeResult = parseMaxPageSize(call.request.queryParameters.getAll(MAX_PAGE_SIZE_PARAM))) {
            is AppResult.Success -> {
                sizeResult.data
            }

            is AppResult.Error -> {
                respondPaginationFailure(call, sizeResult.errorType)
                return null
            }
        }
    val cursor =
        when (
            val tokenResult =
                parsePageToken(
                    rawValues = call.request.queryParameters.getAll(CURSOR_QUERY_PARAM),
                    codec = codec,
                    context = context,
                    parsePayload = parsePayload,
                )
        ) {
            is AppResult.Success -> {
                tokenResult.data
            }

            is AppResult.Error -> {
                respondPaginationFailure(call, tokenResult.errorType)
                return null
            }
        }
    return PaginationQuery(maxPageSize = maxPageSize, cursor = cursor)
}

private suspend fun respondPaginationFailure(
    call: ApplicationCall,
    failure: PaginationParamFailure,
) {
    call.respondProblem(
        status = HttpStatusCode.BadRequest,
        code = failure.code,
        detail = failure.detail,
        errors =
            listOf(
                ProblemFieldError(
                    pointer = failure.pointer,
                    code = failure.code,
                    detail = failure.detail,
                ),
            ),
    )
}

/** Maps a [PageResult] into a [PaginatedResponseDto] and seals `nextPageToken` when [PageResult.hasMore] is true. */
inline fun <D, R> PageResult<D>.toPaginatedResponseDto(
    codec: PaginationCursorCodec,
    context: PaginationCursorContext,
    payloadOf: (D) -> String,
    mapItem: (D) -> R,
): PaginatedResponseDto<R> {
    val nextPageToken =
        if (hasMore) {
            items.lastOrNull()?.let { lastItem -> codec.encode(payloadOf(lastItem), context) }
        } else {
            null
        }
    return PaginatedResponseDto(
        data = items.map(mapItem),
        nextPageToken = nextPageToken,
    )
}
