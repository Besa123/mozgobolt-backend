/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.routing.dto.response

import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VehicleLocationResponseDtoTest {
    @Test
    fun `location updates map to the public response without persistence-only fields`() {
        val recordedAt = Instant.parse("2026-10-31T12:34:56Z")
        val update =
            VehicleLocationUpdate(
                vehicleId = 12,
                vendorUserId = 42,
                latitude = 47.5,
                longitude = 19.0,
                recordedAt = recordedAt,
                cellId = CellId("opaque-cell"),
                assignmentId = 99,
            )

        assertEquals(
            VehicleLocationResponseDto(
                vehicleId = 12,
                latitude = 47.5,
                longitude = 19.0,
                recordedAt = recordedAt.toString(),
                expiresAt = "2026-10-31T12:39:56Z",
            ),
            update.toLiveResponseDto(recordedAt),
        )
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

        val position = requireNotNull(update.toLiveResponseDto(update.receivedAt))
        val wire = Json.parseToJsonElement(Json.encodeToString(position))

        assertEquals("2026-10-31T12:05:00Z", wire.jsonObject.getValue("expiresAt").jsonPrimitive.content)
        assertNull(update.toLiveResponseDto(Instant.parse("2026-10-31T12:05:00Z")))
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

        assertEquals("2026-10-31T12:05:00Z", requireNotNull(update.toLiveResponseDto(update.receivedAt)).expiresAt)
    }
}
