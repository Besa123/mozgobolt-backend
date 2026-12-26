/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleShiftPauseService
import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import com.mozgobolt.feature.vehicleAssignment.routing.dto.response.ActiveVehicleAssignmentResponseDto
import com.mozgobolt.feature.vehicleAssignment.routing.dto.response.CurrentVendorAssignmentResponseDto
import com.mozgobolt.feature.vehicleAssignment.routing.dto.response.VehicleAssignmentResponseDto
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class VehicleAssignmentRoutesTest {
    private class FakeVehicleAssignmentService :
        VehicleAssignmentService,
        VehicleShiftPauseService {
        var linkResult: AppResult<VehicleAssignment, VehicleAssignmentError> =
            AppResult.Success(
                VehicleAssignment(id = 1L, vehicleId = 10L, vendorUserId = 42L, startedAt = Instant.EPOCH),
            )
        var unlinkResult: AppResult<Unit, VehicleAssignmentError> = AppResult.Success(Unit)
        var endActiveAssignmentResult: AppResult<Unit, VehicleAssignmentError> = AppResult.Success(Unit)
        var pauseResult: AppResult<VehicleAssignment, VehicleAssignmentError> =
            AppResult.Success(
                VehicleAssignment(
                    id = 1L,
                    vehicleId = 10L,
                    vendorUserId = 42L,
                    startedAt = Instant.EPOCH,
                    trackingPaused = true,
                    trackingPausedAt = Instant.parse("2026-12-25T10:15:00Z"),
                ),
            )
        var deleteLocationHistoryResult: AppResult<Unit, VehicleAssignmentError> = AppResult.Success(Unit)
        var resumeResult: AppResult<VehicleAssignment, VehicleAssignmentError> =
            AppResult.Success(
                VehicleAssignment(
                    id = 1L,
                    vehicleId = 10L,
                    vendorUserId = 42L,
                    startedAt = Instant.EPOCH,
                    trackingPaused = false,
                    trackingPausedAt = null,
                ),
            )
        val linkCalls = mutableListOf<Pair<Long, Long>>()
        val linkSessionFamilyIds = mutableListOf<String>()
        val locationSharingChoices = mutableListOf<Boolean>()
        val expectedCurrentAssignmentIds = mutableListOf<Long?>()
        val actorCapacities = mutableListOf<DriverActorCapacity>()
        val driverContactSharingChoices = mutableListOf<Boolean>()
        val unlinkCalls = mutableListOf<Pair<Long, Long>>()
        val endActiveAssignmentCalls = mutableListOf<Pair<Long, Long>>()
        val pauseCalls = mutableListOf<Long>()
        val resumeCalls = mutableListOf<Long>()
        val deleteLocationHistoryCalls = mutableListOf<Pair<Long, Long>>()
        var activeAssignment: ActiveVehicleAssignment? = null
        var activeSessionFamilyId = "test-family"
        val activeAssignmentLookups = mutableListOf<Long>()

        override suspend fun link(
            vendorUserId: Long,
            vehicleId: Long,
            sessionFamilyId: String,
            shareLocationWithCustomers: Boolean,
            expectedCurrentAssignmentId: Long?,
            actorCapacity: DriverActorCapacity,
            driverContactSharingEnabled: Boolean,
        ): AppResult<VehicleAssignment, VehicleAssignmentError> {
            locationSharingChoices += shareLocationWithCustomers
            expectedCurrentAssignmentIds += expectedCurrentAssignmentId
            actorCapacities += actorCapacity
            driverContactSharingChoices += driverContactSharingEnabled
            linkCalls += vendorUserId to vehicleId
            linkSessionFamilyIds += sessionFamilyId
            return when (val result = linkResult) {
                is AppResult.Success -> {
                    AppResult.Success(
                        result.data.copy(
                            locationSharingConsentedAt = Instant.EPOCH.takeIf { shareLocationWithCustomers },
                            actorCapacity = actorCapacity,
                            driverContactSharingEnabled = driverContactSharingEnabled,
                        ),
                    )
                }

                is AppResult.Error -> {
                    result
                }
            }
        }

        override suspend fun pauseActiveAssignment(
            vendorUserId: Long,
        ): AppResult<VehicleAssignment, VehicleAssignmentError> {
            pauseCalls += vendorUserId
            return pauseResult
        }

        override suspend fun resumeActiveAssignment(
            vendorUserId: Long,
        ): AppResult<VehicleAssignment, VehicleAssignmentError> {
            resumeCalls += vendorUserId
            return resumeResult
        }

        override suspend fun unlink(
            vendorUserId: Long,
            vehicleId: Long,
        ): AppResult<Unit, VehicleAssignmentError> {
            unlinkCalls += vendorUserId to vehicleId
            return unlinkResult
        }

        override suspend fun endActiveAssignment(
            adminUserId: Long,
            vehicleId: Long,
        ): AppResult<Unit, VehicleAssignmentError> {
            endActiveAssignmentCalls += adminUserId to vehicleId
            return endActiveAssignmentResult
        }

        override suspend fun endActiveAssignmentForVendorInCompany(
            vendorUserId: Long,
            companyId: Long,
        ) = error("not exercised by this test")

        override suspend fun endAllActiveAssignmentsForCompany(companyId: Long) = error("not exercised by this test")

        override suspend fun findAllForCompany(companyId: Long) = error("not exercised by this test")

        override fun notifyEndedAssignments(assignments: List<VehicleAssignment>) = Unit

        override suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment? =
            error("not exercised by this test")

        override suspend fun findActiveDetailsForVendor(
            vendorUserId: Long,
            sessionFamilyId: String?,
        ): ActiveVehicleAssignment? {
            activeAssignmentLookups += vendorUserId
            return activeAssignment?.copy(
                canSubmitTelemetry = sessionFamilyId != null && sessionFamilyId == activeSessionFamilyId,
            )
        }

        override suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment? =
            error("not exercised by this test")

        override suspend fun deleteLocationHistory(
            vendorUserId: Long,
            assignmentId: Long,
        ): AppResult<Unit, VehicleAssignmentError> {
            deleteLocationHistoryCalls += vendorUserId to assignmentId
            return deleteLocationHistoryResult
        }
    }

    @Test
    fun `current vendor assignment includes vehicle and company details`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleAssignmentService()
            service.activeAssignment =
                ActiveVehicleAssignment(
                    id = 12,
                    vehicleId = 34,
                    companyId = 56,
                    vehicleLabel = "Bakery Van",
                    licensePlate = "ABC-123",
                    canSubmitTelemetry = true,
                )
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { true }) } }
            }

            val response =
                client.get("/api/v1/vehicles/assignments/me") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(
                CurrentVendorAssignmentResponseDto(
                    activeAssignment =
                        ActiveVehicleAssignmentResponseDto(
                            id = 12,
                            vehicleId = 34,
                            companyId = 56,
                            vehicleLabel = "Bakery Van",
                            licensePlate = "ABC-123",
                            canSubmitTelemetry = true,
                        ),
                ),
                Json.decodeFromString<CurrentVendorAssignmentResponseDto>(response.bodyAsText()),
            )
            assertEquals(listOf(42L), service.activeAssignmentLookups)
        }

    @Test
    fun `current assignment response identifies a shift started by another login session`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleAssignmentService()
            service.activeAssignment =
                ActiveVehicleAssignment(
                    id = 12,
                    vehicleId = 34,
                    companyId = 56,
                    vehicleLabel = "Bakery Van",
                    licensePlate = "ABC-123",
                )
            service.activeSessionFamilyId = "starter-session"
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { true }) } }
            }

            val response =
                client.get("/api/v1/vehicles/assignments/me") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR", familyId = "other-session"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val assignment =
                Json.decodeFromString<CurrentVendorAssignmentResponseDto>(response.bodyAsText()).activeAssignment
            assertEquals(false, assignment?.canSubmitTelemetry)
        }

    @Test
    fun `current vendor assignment returns a null state when not linked`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleAssignmentService()
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { true }) } }
            }

            val response =
                client.get("/api/v1/vehicles/assignments/me") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(
                CurrentVendorAssignmentResponseDto(activeAssignment = null),
                Json.decodeFromString<CurrentVendorAssignmentResponseDto>(response.bodyAsText()),
            )
        }

    @Test
    fun `current assignment is vendor-only`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleAssignmentService()
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { true }) } }
            }

            val response =
                client.get("/api/v1/vehicles/assignments/me") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "BUYER"))
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals(emptyList(), service.activeAssignmentLookups)
        }

    @Test
    fun `link unlink and end-active routes forward vendor id and vehicle id`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleAssignmentService()
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { true }) } }
            }
            val sessionFamilyId = "starter-session"
            val token = testAccessTokenFor(userId = 42, role = "VENDOR", familyId = sessionFamilyId)

            val linked =
                client.post("/api/v1/vehicles/10/link") {
                    bearerAuth(token)
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody("""{"shareLocationWithCustomers":true,"expectedCurrentAssignmentId":null}""")
                }
            val unlinked =
                client.post("/api/v1/vehicles/11/unlink") {
                    bearerAuth(token)
                }
            val ended =
                client.post("/api/v1/vehicles/12/assignments/end-active") {
                    bearerAuth(token)
                }

            assertEquals(HttpStatusCode.OK, linked.status)
            assertEquals(
                VehicleAssignmentResponseDto(
                    id = 1,
                    vehicleId = 10,
                    vendorUserId = 42,
                    sharesLocationWithCustomers = true,
                ),
                Json.decodeFromString(linked.bodyAsText()),
            )
            assertEquals(HttpStatusCode.NoContent, unlinked.status)
            assertEquals("", unlinked.bodyAsText())
            assertEquals(HttpStatusCode.NoContent, ended.status)
            assertEquals("", ended.bodyAsText())
            assertEquals(listOf(42L to 10L), service.linkCalls)
            assertEquals(listOf(sessionFamilyId), service.linkSessionFamilyIds)
            assertEquals(listOf(true), service.locationSharingChoices)
            assertEquals(listOf<Long?>(null), service.expectedCurrentAssignmentIds)
            assertEquals(listOf(42L to 11L), service.unlinkCalls)
            assertEquals(listOf(42L to 12L), service.endActiveAssignmentCalls)
        }

    @Test
    fun `link requires an explicit expected current assignment id including null`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleAssignmentService()
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { true }) } }
            }

            val response =
                client.post("/api/v1/vehicles/10/link") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody("""{"shareLocationWithCustomers":true}""")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(emptyList(), service.linkCalls)
        }

    @Test
    fun `link rejects a non-positive expected assignment id`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleAssignmentService()
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { true }) } }
            }

            val response =
                client.post("/api/v1/vehicles/10/link") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody("""{"shareLocationWithCustomers":true,"expectedCurrentAssignmentId":0}""")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(emptyList(), service.linkCalls)
        }

    @Test
    fun `link route maps every assignment domain error to its HTTP status`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleAssignmentService()
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")
            val mappings =
                listOf(
                    VehicleAssignmentError.VEHICLE_NOT_FOUND to HttpStatusCode.NotFound,
                    VehicleAssignmentError.FORBIDDEN to HttpStatusCode.Forbidden,
                    VehicleAssignmentError.VEHICLE_ALREADY_ASSIGNED to HttpStatusCode.Conflict,
                    VehicleAssignmentError.VEHICLE_ARCHIVED to HttpStatusCode.Conflict,
                    VehicleAssignmentError.STALE_ASSIGNMENT to HttpStatusCode.Conflict,
                    VehicleAssignmentError.NOT_LINKED to HttpStatusCode.Conflict,
                    VehicleAssignmentError.NOT_ADMIN to HttpStatusCode.Forbidden,
                    VehicleAssignmentError.NO_ACTIVE_ASSIGNMENT to HttpStatusCode.Conflict,
                )

            mappings.forEach { (error, expectedStatus) ->
                service.linkResult = AppResult.Error(error)

                val response =
                    client.post("/api/v1/vehicles/10/link") {
                        bearerAuth(token)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"shareLocationWithCustomers":false,"expectedCurrentAssignmentId":null}""")
                    }

                assertEquals(expectedStatus, response.status, "wrong status for $error")
            }
            assertEquals(mappings.size, service.linkCalls.size)
        }

    @Test
    fun `malformed vehicle ids are rejected on all assignment mutation routes`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleAssignmentService()
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")

            val responses =
                listOf(
                    client.post("/api/v1/vehicles/not-a-number/link") {
                        bearerAuth(token)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"shareLocationWithCustomers":false,"expectedCurrentAssignmentId":null}""")
                    },
                    client.post("/api/v1/vehicles/not-a-number/unlink") { bearerAuth(token) },
                    client.post("/api/v1/vehicles/not-a-number/assignments/end-active") { bearerAuth(token) },
                )

            responses.forEach { assertEquals(HttpStatusCode.BadRequest, it.status) }
            assertEquals(emptyList(), service.linkCalls)
            assertEquals(emptyList(), service.unlinkCalls)
            assertEquals(emptyList(), service.endActiveAssignmentCalls)
        }

    @Test
    fun `assignment mutation routes reject buyers before calling the service`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleAssignmentService()
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 42, role = "BUYER")

            val responses =
                listOf(
                    client.post("/api/v1/vehicles/10/link") {
                        bearerAuth(token)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"shareLocationWithCustomers":false,"expectedCurrentAssignmentId":null}""")
                    },
                    client.post("/api/v1/vehicles/10/unlink") { bearerAuth(token) },
                    client.post("/api/v1/vehicles/10/assignments/end-active") { bearerAuth(token) },
                )

            responses.forEach { assertEquals(HttpStatusCode.Forbidden, it.status) }
            assertEquals(emptyList(), service.linkCalls)
            assertEquals(emptyList(), service.unlinkCalls)
            assertEquals(emptyList(), service.endActiveAssignmentCalls)
        }

    @Test
    fun `unverified vendor receives 403 EMAIL_NOT_VERIFIED on assignment routes before service calls`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleAssignmentService()
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { false }) } }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")

            val responses =
                listOf(
                    client.get("/api/v1/vehicles/assignments/me") { bearerAuth(token) },
                    client.post("/api/v1/vehicles/10/link") {
                        bearerAuth(token)
                        header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                        setBody("""{"shareLocationWithCustomers":false,"expectedCurrentAssignmentId":null}""")
                    },
                    client.post("/api/v1/vehicles/10/unlink") { bearerAuth(token) },
                    client.post("/api/v1/vehicles/10/assignments/end-active") { bearerAuth(token) },
                )

            responses.forEach { response ->
                assertEquals(HttpStatusCode.Forbidden, response.status)
                assertEquals("EMAIL_NOT_VERIFIED", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            }
            assertEquals(emptyList(), service.linkCalls)
            assertEquals(emptyList(), service.unlinkCalls)
            assertEquals(emptyList(), service.endActiveAssignmentCalls)
        }

    @Test
    fun `pause and resume routes update state, enforce vendor role and verified email, and map errors`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleAssignmentService()
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { true }) } }
            }
            val vendorToken = testAccessTokenFor(userId = 42, role = "VENDOR")
            val buyerToken = testAccessTokenFor(userId = 99, role = "BUYER")

            val pauseOk = client.post("/api/v1/vehicles/assignments/me/pause") { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.OK, pauseOk.status)
            val pausedDto = Json.decodeFromString<VehicleAssignmentResponseDto>(pauseOk.bodyAsText())
            assertEquals(true, pausedDto.trackingPaused)
            assertEquals("2026-12-25T10:15:00Z", pausedDto.trackingPausedAt)

            val resumeOk = client.post("/api/v1/vehicles/assignments/me/resume") { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.OK, resumeOk.status)
            val resumedDto = Json.decodeFromString<VehicleAssignmentResponseDto>(resumeOk.bodyAsText())
            assertEquals(false, resumedDto.trackingPaused)
            assertEquals(null, resumedDto.trackingPausedAt)

            service.pauseResult = AppResult.Error(VehicleAssignmentError.ALREADY_PAUSED)
            val alreadyPaused = client.post("/api/v1/vehicles/assignments/me/pause") { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.Conflict, alreadyPaused.status)
            assertEquals("ALREADY_PAUSED", Json.decodeFromString<ProblemDetails>(alreadyPaused.bodyAsText()).code)

            service.resumeResult = AppResult.Error(VehicleAssignmentError.NOT_PAUSED)
            val notPaused = client.post("/api/v1/vehicles/assignments/me/resume") { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.Conflict, notPaused.status)
            assertEquals("NOT_PAUSED", Json.decodeFromString<ProblemDetails>(notPaused.bodyAsText()).code)

            assertEquals(
                HttpStatusCode.Forbidden,
                client.post("/api/v1/vehicles/assignments/me/pause") { bearerAuth(buyerToken) }.status,
            )
            assertEquals(
                HttpStatusCode.Forbidden,
                client.post("/api/v1/vehicles/assignments/me/resume") { bearerAuth(buyerToken) }.status,
            )
            assertEquals(listOf(42L, 42L), service.pauseCalls)
            assertEquals(listOf(42L, 42L), service.resumeCalls)
        }

    @Test
    fun `link maps TRACKING_NOTICE_REQUIRED to 428 and validates actorCapacity and contact sharing`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleAssignmentService()
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")

            val invalidCapacity =
                client.post("/api/v1/vehicles/10/link") {
                    bearerAuth(token)
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(
                        """{"shareLocationWithCustomers":true,"expectedCurrentAssignmentId":null,""" +
                            """"actorCapacity":"INVALID"}""",
                    )
                }
            assertEquals(HttpStatusCode.BadRequest, invalidCapacity.status)
            assertEquals(emptyList(), service.linkCalls)

            service.linkResult = AppResult.Error(VehicleAssignmentError.TRACKING_NOTICE_REQUIRED)
            val noticeRequired =
                client.post("/api/v1/vehicles/10/link") {
                    bearerAuth(token)
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    setBody(
                        """{"shareLocationWithCustomers":true,"expectedCurrentAssignmentId":null,""" +
                            """"driverContactSharingEnabled":true,"actorCapacity":"CONTRACTOR_SOLE_PROPRIETOR"}""",
                    )
                }
            assertEquals(HttpStatusCode.PreconditionRequired, noticeRequired.status)
            assertEquals(
                "TRACKING_NOTICE_REQUIRED",
                Json.decodeFromString<ProblemDetails>(noticeRequired.bodyAsText()).code,
            )
            assertEquals(listOf(DriverActorCapacity.CONTRACTOR_SOLE_PROPRIETOR), service.actorCapacities)
            assertEquals(listOf(true), service.driverContactSharingChoices)
        }

    @Test
    fun `current assignment includes pause status fields`() =
        testApplication {
            configureTestEnvironment()
            val pausedAt = Instant.parse("2026-12-25T10:15:00Z")
            val service =
                FakeVehicleAssignmentService().apply {
                    activeAssignment =
                        ActiveVehicleAssignment(
                            id = 12,
                            vehicleId = 34,
                            companyId = 56,
                            vehicleLabel = "Bakery Van",
                            licensePlate = "ABC-123",
                            canSubmitTelemetry = true,
                            trackingPaused = true,
                            trackingPausedAt = pausedAt,
                        )
                }
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { true }) } }
            }

            val response =
                client.get("/api/v1/vehicles/assignments/me") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }
            assertEquals(HttpStatusCode.OK, response.status)
            val dto =
                Json.decodeFromString<CurrentVendorAssignmentResponseDto>(response.bodyAsText()).activeAssignment
            assertEquals(true, dto?.trackingPaused)
            assertEquals(pausedAt.toString(), dto?.trackingPausedAt)
        }

    @Test
    fun `delete location history handles 204, 404, 409 LEGAL_HOLD_ACTIVE, 400, 401, and 403`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleAssignmentService()
            application {
                installTestModules()
                routing { apiV1 { vehicleAssignmentRoutes(service, isUserEmailVerified = { true }) } }
            }
            val vendorToken = testAccessTokenFor(userId = 42, role = "VENDOR")
            val buyerToken = testAccessTokenFor(userId = 42, role = "BUYER")

            assertEquals(
                HttpStatusCode.Unauthorized,
                client.delete("/api/v1/vehicles/assignments/99/location-history").status,
            )
            assertEquals(
                HttpStatusCode.Forbidden,
                client
                    .delete("/api/v1/vehicles/assignments/99/location-history") {
                        bearerAuth(buyerToken)
                    }.status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client
                    .delete("/api/v1/vehicles/assignments/0/location-history") {
                        bearerAuth(vendorToken)
                    }.status,
            )

            assertEquals(
                HttpStatusCode.NoContent,
                client
                    .delete("/api/v1/vehicles/assignments/99/location-history") {
                        bearerAuth(vendorToken)
                    }.status,
            )
            assertEquals(listOf(42L to 99L), service.deleteLocationHistoryCalls)

            service.deleteLocationHistoryResult = AppResult.Error(VehicleAssignmentError.ASSIGNMENT_NOT_FOUND)
            val notFound =
                client.delete("/api/v1/vehicles/assignments/99/location-history") {
                    bearerAuth(vendorToken)
                }
            assertEquals(HttpStatusCode.NotFound, notFound.status)
            assertEquals(
                "ASSIGNMENT_NOT_FOUND",
                Json.decodeFromString<ProblemDetails>(notFound.bodyAsText()).code,
            )

            service.deleteLocationHistoryResult = AppResult.Error(VehicleAssignmentError.LEGAL_HOLD_ACTIVE)
            val conflict =
                client.delete("/api/v1/vehicles/assignments/99/location-history") {
                    bearerAuth(vendorToken)
                }
            assertEquals(HttpStatusCode.Conflict, conflict.status)
            assertEquals(
                "LEGAL_HOLD_ACTIVE",
                Json.decodeFromString<ProblemDetails>(conflict.bodyAsText()).code,
            )
        }
}
