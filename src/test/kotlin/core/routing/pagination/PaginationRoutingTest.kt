/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.routing.pagination

import com.mozgobolt.core.data.security.AesGcmPaginationCursorCodec
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.DEFAULT_MAX_PAGE_SIZE
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.MAX_ALLOWED_PAGE_SIZE
import com.mozgobolt.core.domain.pagination.PaginationCursorContext
import com.mozgobolt.core.domain.pagination.pageResultFromOversized
import com.mozgobolt.core.domain.pagination.parseIdKeysetCursor
import com.mozgobolt.core.domain.pagination.parseJoinedAtIdKeysetCursor
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class PaginationRoutingTest {
    private val context =
        PaginationCursorContext(
            endpoint = "GET /api/v1/saved-locations",
            principalId = 10L,
            scopeKey = "",
            sortSpec = "id:asc",
        )

    @Test
    fun `parseMaxPageSize defaults, clamps oversized values, and rejects invalid inputs`() {
        assertEquals(AppResult.Success(DEFAULT_MAX_PAGE_SIZE), parseMaxPageSize(null))
        assertEquals(AppResult.Success(DEFAULT_MAX_PAGE_SIZE), parseMaxPageSize(emptyList()))
        assertEquals(AppResult.Success(1), parseMaxPageSize(listOf("1")))
        assertEquals(AppResult.Success(100), parseMaxPageSize(listOf("100")))
        assertEquals(AppResult.Success(MAX_ALLOWED_PAGE_SIZE), parseMaxPageSize(listOf("500")))

        listOf(
            listOf(""),
            listOf("   "),
            listOf("0"),
            listOf("-1"),
            listOf("abc"),
            listOf(" 10 "),
            listOf("10", "20"),
        ).forEach { badInput ->
            val result = parseMaxPageSize(badInput)
            val error = (result as AppResult.Error).errorType
            assertEquals("INVALID_PAGINATION_PARAM", error.code, "input=$badInput")
            assertEquals("/maxPageSize", error.pointer)
        }
    }

    @Test
    fun `parsePageToken validates tokens, maps expiration, and rejects bad payloads or duplicates`() {
        var current = Instant.parse("2026-01-01T00:00:00Z")
        val clock =
            object : Clock() {
                override fun getZone(): ZoneId = ZoneOffset.UTC

                override fun withZone(zone: ZoneId?): Clock = this

                override fun instant(): Instant = current
            }
        val codec =
            AesGcmPaginationCursorCodec(
                masterSecret = "${UUID.randomUUID()}-${UUID.randomUUID()}",
                ttl = 5.minutes,
                clock = clock,
            )
        val validToken = codec.encode("id:42", context)

        assertEquals(
            AppResult.Success(null),
            parsePageToken(null, codec, context, ::parseIdKeysetCursor),
        )
        assertEquals(
            AppResult.Success(IdKeysetCursor(42L)),
            parsePageToken(listOf(validToken), codec, context, ::parseIdKeysetCursor),
        )

        val duplicate = parsePageToken(listOf(validToken, validToken), codec, context, ::parseIdKeysetCursor)
        assertEquals("INVALID_PAGE_TOKEN", (duplicate as AppResult.Error).errorType.code)

        val blank = parsePageToken(listOf("  "), codec, context, ::parseIdKeysetCursor)
        assertEquals("INVALID_PAGE_TOKEN", (blank as AppResult.Error).errorType.code)

        val wrongPayloadType = parsePageToken(listOf(validToken), codec, context, ::parseJoinedAtIdKeysetCursor)
        assertEquals("INVALID_PAGE_TOKEN", (wrongPayloadType as AppResult.Error).errorType.code)

        val tampered = parsePageToken(listOf("${validToken.dropLast(1)}A"), codec, context, ::parseIdKeysetCursor)
        assertEquals("INVALID_PAGE_TOKEN", (tampered as AppResult.Error).errorType.code)

        current = current.plusSeconds(301L)
        val expired = parsePageToken(listOf(validToken), codec, context, ::parseIdKeysetCursor)
        assertEquals("EXPIRED_PAGE_TOKEN", (expired as AppResult.Error).errorType.code)
        assertEquals("/pageToken", expired.errorType.pointer)
    }

    @Test
    fun `pageResultFromOversized detects exact boundary and oversized pages`() {
        val empty = pageResultFromOversized(emptyList<Int>(), limit = 2)
        assertEquals(emptyList(), empty.items)
        assertFalse(empty.hasMore)

        val exact = pageResultFromOversized(listOf(1, 2), limit = 2)
        assertEquals(listOf(1, 2), exact.items)
        assertFalse(exact.hasMore)

        val oversized = pageResultFromOversized(listOf(1, 2, 3), limit = 2)
        assertEquals(listOf(1, 2), oversized.items)
        assertTrue(oversized.hasMore)

        val codec =
            AesGcmPaginationCursorCodec(masterSecret = "${UUID.randomUUID()}-${UUID.randomUUID()}")
        val emptyDto =
            empty.toPaginatedResponseDto(
                codec = codec,
                context = context,
                payloadOf = { IdKeysetCursor(it.toLong()).toPayload() },
                mapItem = { it },
            )
        assertNull(emptyDto.nextPageToken)
    }
}
