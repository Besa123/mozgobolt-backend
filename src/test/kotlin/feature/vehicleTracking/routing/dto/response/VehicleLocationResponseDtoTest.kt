/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.routing.dto.response

import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VehicleLocationResponseDtoTest {
    private val aliasCodec = LiveVehicleAliasCodec(UUID.randomUUID().toString())

    @Test
    fun `location updates map to rotating vehicleAlias, 3-decimal coords, and 30s-bucketed timestamps`() {
        val recordedAt = Instant.parse("2026-10-31T12:34:56Z")
        val update =
            VehicleLocationUpdate(
                vehicleId = 12,
                vendorUserId = 42,
                latitude = 47.49794,
                longitude = 19.04026,
                recordedAt = recordedAt,
                cellId = CellId("opaque-cell"),
                assignmentId = 99,
            )

        val dto = requireNotNull(update.toLiveResponseDto(recordedAt, aliasCodec))

        assertTrue(Regex("^[0-9a-f]{16}$").matches(dto.vehicleAlias))
        assertEquals(
            VehicleLocationResponseDto(
                vehicleAlias = aliasCodec.encode(vehicleId = 12, assignmentId = 99, asOf = recordedAt),
                latitude = 47.498,
                longitude = 19.040,
                recordedAt = "2026-10-31T12:34:30Z",
                expiresAt = "2026-10-31T12:39:30Z",
            ),
            dto,
        )
    }

    @Test
    fun `LiveVehicleAliasCodec rotates across 15-minute windows and separates assignments`() {
        val bucket1Start = Instant.ofEpochSecond(900L * 100)
        val bucket1End = Instant.ofEpochSecond(900L * 100 + 899L)
        val bucket2Start = Instant.ofEpochSecond(900L * 101)

        val alias1 = aliasCodec.encode(vehicleId = 12, assignmentId = 99, asOf = bucket1Start)
        val alias1Later = aliasCodec.encode(vehicleId = 12, assignmentId = 99, asOf = bucket1End)
        val alias2 = aliasCodec.encode(vehicleId = 12, assignmentId = 99, asOf = bucket2Start)
        val otherAssignment = aliasCodec.encode(vehicleId = 12, assignmentId = 100, asOf = bucket1Start)

        assertEquals(alias1, alias1Later)
        assertNotEquals(alias1, alias2)
        assertNotEquals(alias1, otherAssignment)
    }

    @Test
    fun `the wire deadline starts at the time of the GPS fix, not its later receipt`() {
        val update =
            VehicleLocationUpdate(
                vehicleId = 12,
                vendorUserId = 42,
                latitude = 47.5,
                longitude = 19.0,
                recordedAt = Instant.parse("2026-10-31T12:00:00Z"),
                receivedAt = Instant.parse("2026-10-31T12:04:59Z"),
                cellId = CellId("opaque-cell"),
                assignmentId = 99,
            )

        val position = requireNotNull(update.toLiveResponseDto(update.receivedAt, aliasCodec))
        val wire = Json.parseToJsonElement(Json.encodeToString(position))

        val expiresAt =
            wire.jsonObject
                .getValue("expiresAt")
                .jsonPrimitive
                .content
        assertEquals("2026-10-31T12:05:00Z", expiresAt)
        assertNull(update.toLiveResponseDto(Instant.parse("2026-10-31T12:05:00Z"), aliasCodec))
    }

    @Test
    fun `a legacy GPS timestamp ahead of server receipt cannot extend the expiry`() {
        val update =
            VehicleLocationUpdate(
                vehicleId = 12,
                vendorUserId = 42,
                latitude = 47.5,
                longitude = 19.0,
                recordedAt = Instant.parse("2026-10-31T12:06:00Z"),
                receivedAt = Instant.parse("2026-10-31T12:00:00Z"),
                cellId = CellId("opaque-cell"),
                assignmentId = 99,
            )

        assertEquals(
            "2026-10-31T12:05:00Z",
            requireNotNull(update.toLiveResponseDto(update.receivedAt, aliasCodec)).expiresAt,
        )
    }
}
