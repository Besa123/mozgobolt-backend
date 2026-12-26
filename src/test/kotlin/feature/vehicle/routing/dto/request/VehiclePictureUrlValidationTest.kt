/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing.dto.request

import com.mozgobolt.core.domain.patch.PatchField
import kotlin.test.Test
import kotlin.test.assertTrue

class VehiclePictureUrlValidationTest {
    @Test
    fun `create and update DTOs accept null or omitted pictureUrl`() {
        assertTrue(CreateVehicleRequestDto("Truck", "ABC-123", null).validate().isEmpty())
        assertTrue(UpdateVehicleRequestDto(PatchField.Value("ABC-123"), PatchField.Null).validate().isEmpty())
        assertTrue(UpdateVehicleRequestDto(PatchField.Value("ABC-123"), PatchField.Omitted).validate().isEmpty())
    }

    @Test
    fun `create and update DTOs reject all external pictureUrl values including public https`() {
        val externalUrls =
            listOf(
                "https://cdn.example.com/v1.jpg",
                "https://cdn.example.com:443/v1.jpg",
                "https://cdn.example.com/v1.jpg?width=800&fmt=webp",
                "javascript:alert(1)",
                "data:image/svg+xml,<svg/>",
                "http://cdn.example.com/v1.jpg",
                "   ",
                "https://127.0.0.1/a.jpg",
                "https://169.254.169.254/latest/meta-data/",
                "https://metadata.google.internal/a.jpg",
                "https://localhost/a.jpg",
                "https://cdn.example.com/a\u0000b.jpg",
            )

        assertAllRejected(externalUrls)
    }

    @Test
    fun `update DTO accepts own vehicle picture route syntax while create DTO rejects it`() {
        val selfRoute = "/api/v1/vehicles/42/picture"
        assertTrue(CreateVehicleRequestDto("Truck", "ABC-123", selfRoute).validate().isNotEmpty())
        assertTrue(UpdateVehicleRequestDto(PatchField.Omitted, PatchField.Value(selfRoute)).validate().isEmpty())
    }

    private fun assertAllRejected(invalidUrls: List<String>) {
        for (url in invalidUrls) {
            assertTrue(
                CreateVehicleRequestDto("Truck", "ABC-123", url).validate().isNotEmpty(),
                "Expected CreateVehicleRequestDto to reject $url",
            )
            assertTrue(
                UpdateVehicleRequestDto(PatchField.Value("ABC-123"), PatchField.Value(url)).validate().isNotEmpty(),
                "Expected UpdateVehicleRequestDto to reject $url",
            )
        }
    }
}
