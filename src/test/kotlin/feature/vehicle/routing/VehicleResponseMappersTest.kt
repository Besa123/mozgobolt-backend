/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing

import com.mozgobolt.feature.user.routing.FakeUserService
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicle.routing.dto.response.VehicleAvailability
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class VehicleResponseMappersTest {
    private val sampleVehicle =
        Vehicle(
            id = 42L,
            companyId = 7L,
            label = "Van 42",
            licensePlate = "ABC-123",
            pictureUrl = null,
            version = 1L,
            createdAt = Instant.parse("2026-01-01T00:00:00Z"),
        )

    private fun activeAssignmentService(): VehicleRoutesTest.FakeVehicleAssignmentService =
        VehicleRoutesTest.FakeVehicleAssignmentService().apply {
            activeAssignmentForVehicle =
                VehicleAssignment(
                    id = 99L,
                    vehicleId = 42L,
                    vendorUserId = 123L,
                    startedAt = Instant.parse("2026-01-01T00:00:00Z"),
                )
        }

    @Test
    fun `toResponseDtoWithDriverInfo handles driver deleted between transactions without throwing`() =
        runBlocking {
            val userService = FakeUserService().apply { findContactInfoResult = null }

            val dto = sampleVehicle.toResponseDtoWithDriverInfo(activeAssignmentService(), userService)

            assertNull(dto.currentDriverPhoneNumber)
            assertNull(dto.currentDriverWhatsAppLink)
            assertNull(dto.currentDriverViberLink)
            assertNull(dto.currentDriverMessengerLink)
        }

    @Test
    fun `toCompanyResponseDtoWithDriverInfo handles driver deleted between transactions without throwing`() =
        runBlocking {
            val userService = FakeUserService().apply { findContactInfoResult = null }

            val dto = sampleVehicle.toCompanyResponseDtoWithDriverInfo(activeAssignmentService(), userService)

            assertEquals(VehicleAvailability.AVAILABLE, dto.availability)
            assertNull(dto.currentDriverName)
        }
}
