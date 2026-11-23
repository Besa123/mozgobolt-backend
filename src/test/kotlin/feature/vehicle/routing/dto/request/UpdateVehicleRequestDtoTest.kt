/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing.dto.request

import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UpdateVehicleRequestDtoTest {
    @Test
    fun `omitted fields decode as Omitted and are valid`() {
        val request = Json.decodeFromString<UpdateVehicleRequestDto>("""{}""")

        assertEquals(PatchField.Omitted, request.licensePlate)
        assertEquals(PatchField.Omitted, request.pictureUrl)
        assertTrue(request.validateIssues().isEmpty())
    }

    @Test
    fun `explicit null pictureUrl decodes as Null and is valid`() {
        val request = Json.decodeFromString<UpdateVehicleRequestDto>("""{"licensePlate":"ABC-123","pictureUrl":null}""")

        assertEquals(PatchField.Value("ABC-123"), request.licensePlate)
        assertEquals(PatchField.Null, request.pictureUrl)
        assertTrue(request.validateIssues().isEmpty())
    }

    @Test
    fun `present pictureUrl decodes as Value and validates URL`() {
        val valid =
            Json.decodeFromString<UpdateVehicleRequestDto>(
                """{"pictureUrl":"https://cdn.example.com/vehicle.jpg"}""",
            )
        assertEquals(PatchField.Omitted, valid.licensePlate)
        assertEquals(PatchField.Value("https://cdn.example.com/vehicle.jpg"), valid.pictureUrl)
        assertTrue(valid.validateIssues().isEmpty())

        val invalid =
            Json.decodeFromString<UpdateVehicleRequestDto>(
                """{"pictureUrl":"http://cdn.example.com/vehicle.jpg"}""",
            )
        assertEquals(false, invalid.validateIssues().isEmpty())
    }

    @Test
    fun `explicit null licensePlate fails validation with INVALID_VALUE`() {
        val request = Json.decodeFromString<UpdateVehicleRequestDto>("""{"licensePlate":null}""")

        assertEquals(PatchField.Null, request.licensePlate)
        assertEquals(
            listOf(
                ValidationIssue(
                    pointer = "/licensePlate",
                    code = ValidationCodes.INVALID_VALUE,
                    detail = "licensePlate cannot be null",
                ),
            ),
            request.validateIssues(),
        )
    }

    @Test
    fun `blank or overlong licensePlate fails validation`() {
        val blank = Json.decodeFromString<UpdateVehicleRequestDto>("""{"licensePlate":"   "}""")
        assertEquals(ValidationCodes.REQUIRED, blank.validateIssues().single().code)

        val overlong =
            Json.decodeFromString<UpdateVehicleRequestDto>(
                """{"licensePlate":"${"A".repeat(21)}"}""",
            )
        assertEquals(ValidationCodes.TOO_LONG, overlong.validateIssues().single().code)
    }
}
