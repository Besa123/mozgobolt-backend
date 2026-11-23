/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.JoinedAtIdKeysetCursor
import com.mozgobolt.core.domain.pagination.PaginationCursorContext
import com.mozgobolt.core.domain.pagination.PaginationCursorError
import com.mozgobolt.core.domain.pagination.parseIdKeysetCursor
import com.mozgobolt.core.domain.pagination.parseJoinedAtIdKeysetCursor
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class AesGcmPaginationCursorCodecTest {
    private class MutableClock(
        var current: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = current
    }

    private val baseContext =
        PaginationCursorContext(
            endpoint = "GET /api/v1/companies/{id}/members",
            principalId = 42L,
            scopeKey = "companyId=7",
            sortSpec = "joinedAt:asc,id:asc",
        )

    private fun newMasterSecret(): String = "${UUID.randomUUID()}-${UUID.randomUUID()}"

    @Test
    fun `IdKeysetCursor serializes and parses strictly positive ids`() {
        val cursor = IdKeysetCursor(987_654_321L)
        assertEquals("id:987654321", cursor.toPayload())
        assertEquals(cursor, parseIdKeysetCursor("id:987654321"))

        assertFailsWith<IllegalArgumentException> { IdKeysetCursor(0L) }
        assertFailsWith<IllegalArgumentException> { IdKeysetCursor(-1L) }

        listOf(
            "",
            "987",
            "id:",
            "id:0",
            "id:-5",
            "id:+5",
            "id:05",
            "id: 5",
            "id:abc",
            "ts:1:0:1",
        ).forEach { invalid ->
            assertNull(parseIdKeysetCursor(invalid), "expected null for '$invalid'")
        }
    }

    @Test
    fun `JoinedAtIdKeysetCursor serializes and parses timestamp and positive id losslessly`() {
        val joinedAt = Instant.ofEpochSecond(1_765_432_109L, 999_999_999L)
        val cursor = JoinedAtIdKeysetCursor(joinedAt = joinedAt, id = 123L)
        assertEquals("ts:1765432109:999999999:123", cursor.toPayload())
        assertEquals(cursor, parseJoinedAtIdKeysetCursor(cursor.toPayload()))

        val negativeEpoch = JoinedAtIdKeysetCursor(joinedAt = Instant.ofEpochSecond(-10L, 0L), id = 1L)
        assertEquals(negativeEpoch, parseJoinedAtIdKeysetCursor(negativeEpoch.toPayload()))

        assertFailsWith<IllegalArgumentException> { JoinedAtIdKeysetCursor(joinedAt, 0L) }

        listOf(
            "",
            "id:1",
            "ts:1:0",
            "ts:1:0:1:2",
            "ts:1:-1:1",
            "ts:1:1000000000:1",
            "ts:1:0:0",
            "ts:1:0:-1",
            "ts:+1:0:1",
            "ts:01:0:1",
            "ts:1:01:1",
            "ts:1:0:01",
            "ts:999999999999999999:0:1",
        ).forEach { invalid ->
            assertNull(parseJoinedAtIdKeysetCursor(invalid), "expected null for '$invalid'")
        }
    }

    @Test
    fun `encode and decode round-trip payload with fresh non-deterministic ciphertext`() {
        val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
        val codec = AesGcmPaginationCursorCodec(masterSecret = newMasterSecret(), clock = clock)
        val payload = JoinedAtIdKeysetCursor(Instant.parse("2025-12-31T23:59:59.123456Z"), 77L).toPayload()

        val token1 = codec.encode(payload, baseContext)
        val token2 = codec.encode(payload, baseContext)

        assertNotEquals(token1, token2)
        assertFalse('=' in token1)
        assertTrue(token1.length <= 512)
        assertEquals(AppResult.Success(payload), codec.decode(token1, baseContext))
        assertEquals(AppResult.Success(payload), codec.decode(token2, baseContext))
    }

    @Test
    fun `decode rejects AAD mismatches, canonical boundary collisions, and wrong keys`() {
        val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
        val secret1 = newMasterSecret()
        val secret2 = newMasterSecret()
        val codec1 = AesGcmPaginationCursorCodec(masterSecret = secret1, clock = clock)
        val codec2 = AesGcmPaginationCursorCodec(masterSecret = secret2, clock = clock)
        val token = codec1.encode("id:15", baseContext)

        val mismatchedContexts =
            listOf(
                baseContext.copy(endpoint = "GET /api/v1/companies"),
                baseContext.copy(principalId = 43L),
                baseContext.copy(scopeKey = "companyId=8"),
                baseContext.copy(sortSpec = "id:asc"),
            )
        mismatchedContexts.forEach { wrongContext ->
            assertEquals(AppResult.Error(PaginationCursorError.MALFORMED), codec1.decode(token, wrongContext))
        }
        assertEquals(AppResult.Error(PaginationCursorError.MALFORMED), codec2.decode(token, baseContext))

        val boundaryContextA =
            PaginationCursorContext(endpoint = "a:b", principalId = 1L, scopeKey = "c", sortSpec = "id:asc")
        val boundaryContextB =
            PaginationCursorContext(endpoint = "a", principalId = 1L, scopeKey = "b:c", sortSpec = "id:asc")
        val boundaryToken = codec1.encode("id:1", boundaryContextA)
        assertEquals(AppResult.Error(PaginationCursorError.MALFORMED), codec1.decode(boundaryToken, boundaryContextB))
    }

    @Test
    fun `decode rejects blank, oversized, padded, malformed base64, and tampered tokens`() {
        val clock = MutableClock(Instant.parse("2026-01-01T00:00:00Z"))
        val codec = AesGcmPaginationCursorCodec(masterSecret = newMasterSecret(), clock = clock)
        val token = codec.encode("id:5", baseContext)

        assertEquals(AppResult.Error(PaginationCursorError.MALFORMED), codec.decode("", baseContext))
        assertEquals(AppResult.Error(PaginationCursorError.MALFORMED), codec.decode("   ", baseContext))
        assertEquals(AppResult.Error(PaginationCursorError.MALFORMED), codec.decode("a".repeat(513), baseContext))
        assertEquals(AppResult.Error(PaginationCursorError.MALFORMED), codec.decode("$token=", baseContext))
        assertEquals(AppResult.Error(PaginationCursorError.MALFORMED), codec.decode("not!base64!", baseContext))
        assertEquals(
            AppResult.Error(PaginationCursorError.MALFORMED),
            codec.decode(Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(20)), baseContext),
        )

        val rawBytes = Base64.getUrlDecoder().decode(token)
        rawBytes[rawBytes.lastIndex] = (rawBytes.last().toInt() xor 0x01).toByte()
        val tampered = Base64.getUrlEncoder().withoutPadding().encodeToString(rawBytes)
        assertEquals(AppResult.Error(PaginationCursorError.MALFORMED), codec.decode(tampered, baseContext))
    }

    @Test
    fun `decode accepts token at exact expiration second and returns EXPIRED afterwards`() {
        val start = Instant.parse("2026-01-01T00:00:00Z")
        val clock = MutableClock(start)
        val codec = AesGcmPaginationCursorCodec(masterSecret = newMasterSecret(), ttl = 60.minutes, clock = clock)
        val token = codec.encode("id:99", baseContext)

        clock.current = start.plusSeconds(3_600L)
        assertEquals(AppResult.Success("id:99"), codec.decode(token, baseContext))

        clock.current = start.plusSeconds(3_601L)
        assertEquals(AppResult.Error(PaginationCursorError.EXPIRED), codec.decode(token, baseContext))
    }
}
