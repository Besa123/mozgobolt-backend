/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.pagination

import com.mozgobolt.core.domain.AppResult
import java.time.DateTimeException
import java.time.Instant

/** Default page size when `maxPageSize` is omitted by the caller. */
const val DEFAULT_MAX_PAGE_SIZE = 50

/** Maximum page size allowed on keyset-paginated list endpoints. */
const val MAX_ALLOWED_PAGE_SIZE = 100

private const val ID_CURSOR_PREFIX = "id:"
private const val TS_CURSOR_PREFIX = "ts"
private const val TS_CURSOR_PARTS = 4
private const val TS_NANO_PART_INDEX = 2
private const val TS_ID_PART_INDEX = 3
private const val MAX_NANOSECOND = 999_999_999

/** A bounded page of items and whether additional records exist after the page. */
data class PageResult<T>(
    /** Items returned for the current page, at most the requested page limit. */
    val items: List<T>,
    /** Whether at least one more matching record follows the last item in [items]. */
    val hasMore: Boolean,
)

/** Keyset cursor backed by a strictly positive surrogate or entity identifier. */
data class IdKeysetCursor(
    /** Strictly positive identifier of the last returned item. */
    val id: Long,
) {
    init {
        require(id > 0L) { "IdKeysetCursor id must be positive, got $id" }
    }

    /** Encodes this cursor into its canonical `"id:<long>"` payload. */
    fun toPayload(): String = "$ID_CURSOR_PREFIX$id"
}

/** Keyset cursor backed by `(joinedAt, id)` ascending order. */
data class JoinedAtIdKeysetCursor(
    /** Join timestamp of the last returned membership row. */
    val joinedAt: Instant,
    /** Strictly positive membership identifier used as a deterministic tie-breaker. */
    val id: Long,
) {
    init {
        require(id > 0L) { "Cursor id must be positive, got $id" }
    }

    /** Encodes this cursor into its canonical `"ts:<epochSec>:<nano>:<id>"` payload. */
    fun toPayload(): String = listOf(TS_CURSOR_PREFIX, joinedAt.epochSecond, joinedAt.nano, id).joinToString(":")
}

/** Authenticated request context bound into the AEAD cursor AAD. */
data class PaginationCursorContext(
    /** Canonical route template such as `"GET /api/v1/companies"`. */
    val endpoint: String,
    /** Authenticated caller ID preventing cross-user cursor replay. */
    val principalId: Long,
    /** Resource-scoping attribute such as `"companyId=42"`, or empty when user-global. */
    val scopeKey: String = "",
    /** Deterministic sort specification for the endpoint. */
    val sortSpec: String,
)

/** Failure modes when decoding an opaque pagination cursor token. */
enum class PaginationCursorError {
    /** Token failed structural, Base64URL, AEAD authentication, or payload validation. */
    MALFORMED,

    /** Token authenticated cleanly, but its embedded expiration timestamp has elapsed. */
    EXPIRED,
}

/** Encodes and decodes opaque pagination cursor tokens bound to [PaginationCursorContext]. */
interface PaginationCursorCodec {
    /** Seals [payload] with [context] as authenticated data and returns an opaque cursor token. */
    fun encode(
        payload: String,
        context: PaginationCursorContext,
    ): String

    /** Verifies, decrypts, and checks expiration of [token] against [context]. */
    fun decode(
        token: String,
        context: PaginationCursorContext,
    ): AppResult<String, PaginationCursorError>
}

/** Parses a canonical `"id:<long>"` cursor payload, returning `null` if invalid. */
fun parseIdKeysetCursor(payload: String): IdKeysetCursor? {
    if (!payload.startsWith(ID_CURSOR_PREFIX)) return null
    val rawId = payload.removePrefix(ID_CURSOR_PREFIX)
    return parseStrictPositiveLong(rawId)?.let(::IdKeysetCursor)
}

/** Parses a canonical `"ts:<epochSec>:<nano>:<id>"` cursor payload, returning `null` if invalid. */
fun parseJoinedAtIdKeysetCursor(payload: String): JoinedAtIdKeysetCursor? {
    val parts = payload.split(':')
    if (parts.size != TS_CURSOR_PARTS || parts[0] != TS_CURSOR_PREFIX) return null
    return parseJoinedAtIdCursorParts(parts)
}

private fun parseJoinedAtIdCursorParts(parts: List<String>): JoinedAtIdKeysetCursor? {
    val epochSec = parseStrictLong(parts[1]) ?: return null
    val nano = parseStrictInt(parts[TS_NANO_PART_INDEX])?.takeIf { it in 0..MAX_NANOSECOND }
    val id = parseStrictPositiveLong(parts[TS_ID_PART_INDEX])
    if (nano == null || id == null) return null

    return instantOfEpochOrNull(epochSec = epochSec, nano = nano)?.let { joinedAt ->
        JoinedAtIdKeysetCursor(joinedAt = joinedAt, id = id)
    }
}

private fun instantOfEpochOrNull(
    epochSec: Long,
    nano: Int,
): Instant? =
    try {
        Instant.ofEpochSecond(epochSec, nano.toLong())
    } catch (_: DateTimeException) {
        null
    }

/** Slices an oversized (`limit + 1`) query result into a bounded [PageResult]. */
fun <T> pageResultFromOversized(
    rows: List<T>,
    limit: Int,
): PageResult<T> {
    require(limit >= 1) { "Page limit must be positive, got $limit" }
    val hasMore = rows.size > limit
    val items = if (hasMore) rows.take(limit) else rows
    return PageResult(items = items, hasMore = hasMore)
}

private fun parseStrictLong(raw: String): Long? = raw.toLongOrNull()?.takeIf { parsed -> parsed.toString() == raw }

private fun parseStrictPositiveLong(raw: String): Long? = parseStrictLong(raw)?.takeIf { parsed -> parsed > 0L }

private fun parseStrictInt(raw: String): Int? = raw.toIntOrNull()?.takeIf { parsed -> parsed.toString() == raw }
