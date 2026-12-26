/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing

import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.user.domain.model.DriverContactInfo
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

    private val secondVehicle =
        Vehicle(
            id = 43L,
            companyId = 7L,
            label = "Van 43",
            licensePlate = "DEF-456",
            pictureUrl = null,
            version = 1L,
            createdAt = Instant.parse("2026-01-01T00:00:00Z"),
        )

    private val unassignedVehicle =
        Vehicle(
            id = 44L,
            companyId = 7L,
            label = "Van 44",
            licensePlate = "GHI-789",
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

            val dto =
                sampleVehicle.toCompanyResponseDtoWithDriverInfo(
                    vehicleAssignmentService = activeAssignmentService(),
                    userService = userService,
                    callerRole = CompanyRole.ADMIN,
                )

            assertEquals(VehicleAvailability.AVAILABLE, dto.availability)
            assertNull(dto.currentDriverName)
        }

    @Test
    fun `toCompanyResponseDtoWithDriverInfo defaults callerRole to MEMBER and hides peer driver details`() =
        runBlocking {
            val userService =
                FakeUserService().apply {
                    findContactInfosByIdsResult =
                        mapOf(123L to DriverContactInfo("Peer Driver", "+36123", null, null, null))
                }

            val dto = sampleVehicle.toCompanyResponseDtoWithDriverInfo(activeAssignmentService(), userService)

            assertEquals(emptyList(), userService.findContactInfosByIdsCalls)
            assertEquals(VehicleAvailability.IN_USE, dto.availability)
            assertNull(dto.currentDriverName)
            assertNull(dto.currentDriverPhoneNumber)
        }

    @Test
    fun `toCompanyResponseDtosWithDriverInfo batch-fetches all drivers for admin`() =
        runBlocking {
            val assignmentService =
                VehicleRoutesTest.FakeVehicleAssignmentService().apply {
                    activeAssignmentsByVehicleId =
                        mapOf(
                            42L to VehicleAssignment(1L, 42L, vendorUserId = 100L, startedAt = Instant.now()),
                            43L to VehicleAssignment(2L, 43L, vendorUserId = 200L, startedAt = Instant.now()),
                        )
                }
            val userService =
                FakeUserService().apply {
                    findContactInfosByIdsResult =
                        mapOf(
                            100L to DriverContactInfo("Driver 100", "+36100", null, null, null),
                            200L to DriverContactInfo("Driver 200", "+36200", null, null, null),
                        )
                }

            val dtos =
                listOf(sampleVehicle, secondVehicle, unassignedVehicle).toCompanyResponseDtosWithDriverInfo(
                    vehicleAssignmentService = assignmentService,
                    userService = userService,
                    viewerUserId = 100L,
                    callerRole = CompanyRole.ADMIN,
                )

            assertEquals(listOf(listOf(42L, 43L, 44L)), assignmentService.findActiveForVehiclesCalls)
            assertEquals(emptyList(), assignmentService.findActiveForVehicleCalls)
            assertEquals(listOf(setOf(100L, 200L)), userService.findContactInfosByIdsCalls)
            assertEquals(emptyList(), userService.findContactInfoCalls)
            assertEquals(VehicleAvailability.IN_USE, dtos[0].availability)
            assertEquals("Driver 100", dtos[0].currentDriverName)
            assertEquals(VehicleAvailability.IN_USE, dtos[1].availability)
            assertEquals("Driver 200", dtos[1].currentDriverName)
            assertEquals(VehicleAvailability.AVAILABLE, dtos[2].availability)
            assertNull(dtos[2].currentDriverName)
        }

    @Test
    fun `toCompanyResponseDtosWithDriverInfo filters peer vendor IDs before querying userService for member`() =
        runBlocking {
            val assignmentService =
                VehicleRoutesTest.FakeVehicleAssignmentService().apply {
                    activeAssignmentsByVehicleId =
                        mapOf(
                            42L to VehicleAssignment(1L, 42L, vendorUserId = 100L, startedAt = Instant.now()),
                            43L to VehicleAssignment(2L, 43L, vendorUserId = 200L, startedAt = Instant.now()),
                        )
                }
            val userService =
                FakeUserService().apply {
                    findContactInfosByIdsResult =
                        mapOf(
                            100L to DriverContactInfo("Self Driver", "+36100", null, null, null),
                            200L to DriverContactInfo("Peer Driver", "+36200", null, null, null),
                        )
                }

            val dtos =
                listOf(sampleVehicle, secondVehicle, unassignedVehicle).toCompanyResponseDtosWithDriverInfo(
                    vehicleAssignmentService = assignmentService,
                    userService = userService,
                    viewerUserId = 100L,
                    callerRole = CompanyRole.MEMBER,
                )

            assertEquals(listOf(setOf(100L)), userService.findContactInfosByIdsCalls)
            assertEquals(emptyList(), userService.findContactInfoCalls)
            assertEquals(VehicleAvailability.IN_USE, dtos[0].availability)
            assertEquals("Self Driver", dtos[0].currentDriverName)
            assertEquals("+36100", dtos[0].currentDriverPhoneNumber)
            assertEquals(VehicleAvailability.IN_USE, dtos[1].availability)
            assertNull(dtos[1].currentDriverName)
            assertNull(dtos[1].currentDriverPhoneNumber)
            assertEquals(VehicleAvailability.AVAILABLE, dtos[2].availability)
        }

    @Test
    fun `toCompanyResponseDtosWithDriverInfo skips userService when member sees only peer shifts`() =
        runBlocking {
            val assignmentService =
                VehicleRoutesTest.FakeVehicleAssignmentService().apply {
                    activeAssignmentsByVehicleId =
                        mapOf(43L to VehicleAssignment(2L, 43L, vendorUserId = 200L, startedAt = Instant.now()))
                }
            val userService = FakeUserService()

            val dtos =
                listOf(secondVehicle).toCompanyResponseDtosWithDriverInfo(
                    vehicleAssignmentService = assignmentService,
                    userService = userService,
                    viewerUserId = 100L,
                    callerRole = CompanyRole.MEMBER,
                )

            assertEquals(emptyList(), userService.findContactInfosByIdsCalls)
            assertEquals(VehicleAvailability.IN_USE, dtos.single().availability)
            assertNull(dtos.single().currentDriverName)
        }

    @Test
    fun `toCompanyResponseDtosWithDriverInfo short-circuits empty list without querying services`() =
        runBlocking {
            val assignmentService = VehicleRoutesTest.FakeVehicleAssignmentService()
            val userService = FakeUserService()

            val dtos =
                emptyList<Vehicle>().toCompanyResponseDtosWithDriverInfo(
                    vehicleAssignmentService = assignmentService,
                    userService = userService,
                    viewerUserId = 100L,
                    callerRole = CompanyRole.ADMIN,
                )

            assertEquals(emptyList(), dtos)
            assertEquals(emptyList(), assignmentService.findActiveForVehiclesCalls)
            assertEquals(emptyList(), userService.findContactInfosByIdsCalls)
        }
}
