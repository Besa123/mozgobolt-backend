/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.pageResultFromOversized
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.modules.plugin.InMemoryGcraLimiter
import com.mozgobolt.core.modules.plugin.LocalRateLimitBackend
import com.mozgobolt.core.modules.plugin.UPLOAD_BYTES_LIMIT
import com.mozgobolt.core.modules.plugin.UPLOAD_KIB_MAX_PER_WINDOW
import com.mozgobolt.core.modules.plugin.UPLOAD_KIB_WINDOW
import com.mozgobolt.core.modules.plugin.installRateLimitBackend
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.routing.dto.response.ProblemFieldError
import com.mozgobolt.core.routing.pagination.PaginatedResponseDto
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.testPaginationCursorCodec
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.user.domain.model.DriverContactInfo
import com.mozgobolt.feature.user.routing.FakeUserService
import com.mozgobolt.feature.user.routing.patchJson
import com.mozgobolt.feature.user.routing.postJson
import com.mozgobolt.feature.vehicle.domain.LiveVehicleQueryService
import com.mozgobolt.feature.vehicle.domain.VehicleService
import com.mozgobolt.feature.vehicle.domain.model.CompanyVehiclesPage
import com.mozgobolt.feature.vehicle.domain.model.LiveVehicleDetails
import com.mozgobolt.feature.vehicle.domain.model.PictureUrl
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehiclePicture
import com.mozgobolt.feature.vehicle.domain.model.VehiclePictureResult
import com.mozgobolt.feature.vehicle.domain.model.VehicleUpdate
import com.mozgobolt.feature.vehicle.routing.dto.response.BuyerLiveVehicleResponseDto
import com.mozgobolt.feature.vehicle.routing.dto.response.CompanyVehicleResponseDto
import com.mozgobolt.feature.vehicle.routing.dto.response.VehicleAvailability
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VehicleRoutesTest {
    internal class FakeVehicleService :
        VehicleService,
        LiveVehicleQueryService {
        data class UpdateVehicleCall(
            val adminUserId: Long,
            val companyId: Long,
            val vehicleId: Long,
            val licensePlate: PatchField<String>,
            val pictureUrl: PatchField<String>,
            val expectedVersion: Long,
        )

        var createVehicleCallCount = 0
            private set
        var createVehicleResult: AppResult<Vehicle, VehicleError> =
            AppResult.Success(
                Vehicle(
                    id = 1,
                    companyId = 1,
                    label = "Truck 1",
                    licensePlate = "ABC-123",
                    pictureUrl = null,
                    createdAt = Instant.now(),
                ),
            )
        var updateVehicleResult: AppResult<Vehicle, VehicleError> = createVehicleResult
        var lastUpdateVehicleCall: UpdateVehicleCall? = null
            private set
        var listCompanyVehiclesResult: AppResult<List<Vehicle>, VehicleError> = AppResult.Success(emptyList())
        val listCompanyVehiclesCalls = mutableListOf<Pair<Long, Long>>()
        var findVehicleResult: AppResult<Vehicle, VehicleError> = AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
        var findVehicleCallCount = 0
            private set
        var archiveVehicleCallCount = 0
            private set
        var archiveVehicleResult: AppResult<Unit, VehicleError> = AppResult.Success(Unit)
        var uploadVehiclePictureCallCount = 0
            private set
        var lastUploadExpectedVersion: Long? = null
            private set
        var canUploadPictureResult: VehicleError? = null
        var lastCanUploadExpectedVersion: Long? = null
            private set
        var lastUploadedFile: Path? = null
            private set
        var lastUploadedBytes: ByteArray? = null
            private set
        var uploadVehiclePictureResult: AppResult<Vehicle, VehicleError> = createVehicleResult
        var getVehiclePictureResult: AppResult<VehiclePicture, VehicleError> =
            AppResult.Error(
                VehicleError.VEHICLE_NOT_FOUND,
            )
        var getVehiclePictureCallCount = 0
            private set
        var callerCompanyRole: CompanyRole = CompanyRole.ADMIN
        var liveVehicleByAliasResult: AppResult<LiveVehicleDetails, VehicleError> =
            AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
        var liveVehiclePictureResult: AppResult<VehiclePictureResult, VehicleError> =
            AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)

        override suspend fun findCallerCompanyRole(
            userId: Long,
            companyId: Long,
        ): CompanyRole? = callerCompanyRole

        override suspend fun listCompanyVehiclesWithRole(
            userId: Long,
            companyId: Long,
            maxPageSize: Int,
            cursor: IdKeysetCursor?,
        ): AppResult<CompanyVehiclesPage, VehicleError> =
            listCompanyVehicles(userId, companyId, maxPageSize, cursor).map {
                CompanyVehiclesPage(vehicles = it, callerRole = callerCompanyRole)
            }

        override suspend fun findLiveVehicleByAlias(
            alias: String,
            codec: LiveVehicleAliasCodec,
        ): AppResult<LiveVehicleDetails, VehicleError> = liveVehicleByAliasResult

        override suspend fun getLiveVehiclePictureByAlias(
            alias: String,
            codec: LiveVehicleAliasCodec,
            isNotModified: (Long) -> Boolean,
        ): AppResult<VehiclePictureResult, VehicleError> = liveVehiclePictureResult

        override suspend fun createVehicle(
            adminUserId: Long,
            companyId: Long,
            label: String,
            licensePlate: String,
            pictureUrl: String?,
        ): AppResult<Vehicle, VehicleError> {
            createVehicleCallCount++
            return createVehicleResult
        }

        override suspend fun updateVehicle(
            adminUserId: Long,
            companyId: Long,
            vehicleId: Long,
            update: VehicleUpdate,
            expectedVersion: Long,
        ): AppResult<Vehicle, VehicleError> {
            lastUpdateVehicleCall =
                UpdateVehicleCall(
                    adminUserId = adminUserId,
                    companyId = companyId,
                    vehicleId = vehicleId,
                    licensePlate = update.licensePlate,
                    pictureUrl = update.pictureUrl,
                    expectedVersion = expectedVersion,
                )
            return updateVehicleResult
        }

        override suspend fun listCompanyVehicles(
            userId: Long,
            companyId: Long,
            maxPageSize: Int,
            cursor: IdKeysetCursor?,
        ): AppResult<PageResult<Vehicle>, VehicleError> {
            listCompanyVehiclesCalls += userId to companyId
            return listCompanyVehiclesResult.map { vehicles ->
                val matching =
                    vehicles
                        .filter { cursor == null || it.id > cursor.id }
                        .sortedBy(Vehicle::id)
                        .take(maxPageSize + 1)
                pageResultFromOversized(matching, maxPageSize)
            }
        }

        override suspend fun findVehicle(vehicleId: Long): AppResult<Vehicle, VehicleError> {
            findVehicleCallCount++
            return findVehicleResult
        }

        override suspend fun archiveVehicle(
            adminUserId: Long,
            companyId: Long,
            vehicleId: Long,
        ): AppResult<Unit, VehicleError> {
            archiveVehicleCallCount++
            return archiveVehicleResult
        }

        override suspend fun canUploadPicture(
            adminUserId: Long,
            companyId: Long,
            vehicleId: Long,
            expectedVersion: Long?,
        ): VehicleError? {
            lastCanUploadExpectedVersion = expectedVersion
            return canUploadPictureResult
        }

        override suspend fun uploadVehiclePicture(
            adminUserId: Long,
            companyId: Long,
            vehicleId: Long,
            file: Path,
            expectedVersion: Long?,
        ): AppResult<Vehicle, VehicleError> {
            uploadVehiclePictureCallCount++
            lastUploadExpectedVersion = expectedVersion
            lastUploadedFile = file
            lastUploadedBytes = Files.readAllBytes(file)
            return uploadVehiclePictureResult
        }

        override suspend fun getVehiclePictureForViewer(
            viewerUserId: Long,
            vehicleId: Long,
        ): AppResult<VehiclePicture, VehicleError> {
            getVehiclePictureCallCount++
            return getVehiclePictureResult
        }
    }

    internal class FakeVehicleAssignmentService : VehicleAssignmentService {
        var activeAssignmentForVehicle: VehicleAssignment? = null
        var activeAssignmentsByVehicleId: Map<Long, VehicleAssignment> = emptyMap()
        val findActiveForVehicleCalls = mutableListOf<Long>()
        val findActiveForVehiclesCalls = mutableListOf<List<Long>>()

        override suspend fun link(
            vendorUserId: Long,
            vehicleId: Long,
            sessionFamilyId: String,
            shareLocationWithCustomers: Boolean,
            expectedCurrentAssignmentId: Long?,
            actorCapacity: DriverActorCapacity,
            driverContactSharingEnabled: Boolean,
        ): AppResult<VehicleAssignment, VehicleAssignmentError> = error("not exercised by this test")

        override suspend fun unlink(
            vendorUserId: Long,
            vehicleId: Long,
        ): AppResult<Unit, VehicleAssignmentError> = error("not exercised by this test")

        override suspend fun endActiveAssignment(
            adminUserId: Long,
            vehicleId: Long,
        ): AppResult<Unit, VehicleAssignmentError> = error("not exercised by this test")

        override suspend fun endActiveAssignmentForVendorInCompany(
            vendorUserId: Long,
            companyId: Long,
        ) = error("not exercised by this test")

        override suspend fun endAllActiveAssignmentsForCompany(companyId: Long) = error("not exercised by this test")

        override suspend fun findAllForCompany(companyId: Long) = error("not exercised by this test")

        override fun notifyEndedAssignments(assignments: List<VehicleAssignment>) = Unit

        override suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment? = null

        override suspend fun findActiveDetailsForVendor(
            vendorUserId: Long,
            sessionFamilyId: String?,
        ): ActiveVehicleAssignment? = null

        override suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment? {
            findActiveForVehicleCalls += vehicleId
            return activeAssignmentForVehicle
        }

        override suspend fun findActiveForVehicles(vehicleIds: Collection<Long>): Map<Long, VehicleAssignment> {
            findActiveForVehiclesCalls += vehicleIds.toList()
            if (activeAssignmentsByVehicleId.isNotEmpty()) {
                return vehicleIds
                    .distinct()
                    .mapNotNull { id -> activeAssignmentsByVehicleId[id]?.let { id to it } }
                    .toMap()
            }
            if (vehicleIds.isEmpty()) return emptyMap()
            val result = LinkedHashMap<Long, VehicleAssignment>(vehicleIds.size)
            for (vehicleId in vehicleIds.distinct()) {
                activeAssignmentForVehicle?.let { assignment -> result[vehicleId] = assignment }
            }
            return result
        }
    }

    @Test
    fun `creating a vehicle twice with the same idempotency key does not call the service twice`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")
            val body = """{"label":"Truck 1","licensePlate":"ABC-123"}"""

            val first =
                postJson("/api/v1/companies/1/vehicles", body) {
                    bearerAuth(token)
                    header("Idempotency-Key", "vehicle-key-1")
                }
            val second =
                postJson("/api/v1/companies/1/vehicles", body) {
                    bearerAuth(token)
                    header("Idempotency-Key", "vehicle-key-1")
                }

            assertEquals(HttpStatusCode.Created, first.status)
            assertEquals("\"v1\"", first.headers[HttpHeaders.ETag])
            assertEquals("/api/v1/vehicles/1", first.headers[HttpHeaders.Location])
            assertEquals(HttpStatusCode.Created, second.status)
            assertEquals("\"v1\"", second.headers[HttpHeaders.ETag])
            assertEquals("/api/v1/vehicles/1", second.headers[HttpHeaders.Location])
            assertEquals("true", second.headers["X-Idempotency-Replayed"])
            assertEquals(1, service.createVehicleCallCount, "the handler must not run a second time on replay")
        }

    @Test
    fun `creating a vehicle without an idempotency key returns 400 MISSING_IDEMPOTENCY_KEY`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")
            val body = """{"label":"Truck 1","licensePlate":"ABC-123"}"""

            val response = postJson("/api/v1/companies/1/vehicles", body) { bearerAuth(token) }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("MISSING_IDEMPOTENCY_KEY", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, service.createVehicleCallCount)
        }

    @Test
    fun `creating a vehicle with a blank idempotency key returns 400 INVALID_IDEMPOTENCY_KEY`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")
            val body = """{"label":"Truck 1","licensePlate":"ABC-123"}"""

            val response =
                postJson("/api/v1/companies/1/vehicles", body) {
                    bearerAuth(token)
                    header("Idempotency-Key", " ")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("INVALID_IDEMPOTENCY_KEY", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, service.createVehicleCallCount)
        }

    @Test
    fun `a buyer, not just a vendor, can fetch a single vehicle's details`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            service.findVehicleResult =
                AppResult.Success(
                    Vehicle(
                        id = 1,
                        companyId = 1,
                        label = "Truck 1",
                        licensePlate = "ABC-123",
                        pictureUrl = "https://example.com/truck.png",
                        createdAt = Instant.now(),
                    ),
                )
            val assignments = FakeVehicleAssignmentService()
            assignments.activeAssignmentForVehicle =
                VehicleAssignment(id = 9, vehicleId = 1, vendorUserId = 77, startedAt = Instant.now())
            val users = FakeUserService()
            users.findContactInfoResult =
                DriverContactInfo(
                    displayName = "Alex Vendor",
                    phoneNumber = null,
                    whatsappNumber = null,
                    viberNumber = null,
                    messengerUsername = null,
                )
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                assignments,
                                users,
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response = client.get("/api/v1/vehicles/1") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("\"v1\"", response.headers[HttpHeaders.ETag])
            val responseJson = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(false, "availability" in responseJson)
            assertEquals(false, "currentDriverName" in responseJson)
        }

    @Test
    fun `fetching a single vehicle without authentication is rejected`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                FakeVehicleService(),
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }

            val response = client.get("/api/v1/vehicles/1")

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    @Test
    fun `fetching an unknown vehicle id returns not found`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            service.findVehicleResult = AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response = client.get("/api/v1/vehicles/999") { bearerAuth(token) }

            assertEquals(HttpStatusCode.NotFound, response.status)
        }

    @Test
    fun `an admin can archive a vehicle`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            val response = client.post("/api/v1/companies/1/vehicles/1/archive") { bearerAuth(token) }

            assertEquals(HttpStatusCode.NoContent, response.status)
            assertEquals(1, service.archiveVehicleCallCount)
        }

    @Test
    fun `archiving a vehicle as a non-admin is rejected`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            service.archiveVehicleResult = AppResult.Error(VehicleError.NOT_ADMIN)
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            val response = client.post("/api/v1/companies/1/vehicles/1/archive") { bearerAuth(token) }

            assertEquals(HttpStatusCode.Forbidden, response.status)
        }

    @Test
    fun `archiving a vehicle without authentication is rejected`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                FakeVehicleService(),
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }

            val response = client.post("/api/v1/companies/1/vehicles/1/archive")

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    @Test
    fun `an admin can upload a vehicle picture`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            val response = client.uploadPicture(token, "/api/v1/companies/1/vehicles/1/picture")

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(1, service.uploadVehiclePictureCallCount)
            assertContentEquals(byteArrayOf(1, 2, 3), service.lastUploadedBytes)
            assertFalse(Files.exists(assertNotNull(service.lastUploadedFile)))
        }

    @Test
    fun `uploading a vehicle picture as a non-admin is rejected`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            service.uploadVehiclePictureResult = AppResult.Error(VehicleError.NOT_ADMIN)
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            val response = client.uploadPicture(token, "/api/v1/companies/1/vehicles/1/picture")

            assertEquals(HttpStatusCode.Forbidden, response.status)
        }

    @Test
    fun `an invalid image is rejected`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            service.uploadVehiclePictureResult = AppResult.Error(VehicleError.INVALID_IMAGE)
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            val response = client.uploadPicture(token, "/api/v1/companies/1/vehicles/1/picture")

            assertEquals(HttpStatusCode.BadRequest, response.status)
        }

    @Test
    fun `an unavailable virus scanner returns a retryable service unavailable response`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            service.uploadVehiclePictureResult = AppResult.Error(VehicleError.VIRUS_SCANNER_UNAVAILABLE)
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            val response = client.uploadPicture(token, "/api/v1/companies/1/vehicles/1/picture")

            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertEquals("5", response.headers[io.ktor.http.HttpHeaders.RetryAfter])
            assertTrue(response.bodyAsText().contains("VIRUS_SCANNER_UNAVAILABLE"))
        }

    @Test
    fun `fetching a vehicle's picture returns its bytes when one exists`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            service.getVehiclePictureResult = AppResult.Success(VehiclePicture(byteArrayOf(1, 2, 3), version = 7L))
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response = client.get("/api/v1/vehicles/1/picture") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("private, no-cache", response.headers[io.ktor.http.HttpHeaders.CacheControl])
            assertEquals("cross-origin", response.headers["Cross-Origin-Resource-Policy"])
            assertEquals("\"v7\"", response.headers[io.ktor.http.HttpHeaders.ETag])
            assertEquals(
                "attachment; filename=vehicle-1.jpg",
                response.headers[io.ktor.http.HttpHeaders.ContentDisposition],
            )

            val notModified =
                client.get("/api/v1/vehicles/1/picture") {
                    bearerAuth(token)
                    header(io.ktor.http.HttpHeaders.IfNoneMatch, "\"v7\"")
                }
            assertEquals(HttpStatusCode.NotModified, notModified.status)
            assertEquals("private, no-cache", notModified.headers[io.ktor.http.HttpHeaders.CacheControl])
            assertEquals("cross-origin", notModified.headers["Cross-Origin-Resource-Policy"])
            assertEquals("\"v7\"", notModified.headers[io.ktor.http.HttpHeaders.ETag])
        }

    @Test
    fun `fetching a vehicle's picture when none exists returns not found`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                FakeVehicleService(),
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response = client.get("/api/v1/vehicles/1/picture") { bearerAuth(token) }

            assertEquals(HttpStatusCode.NotFound, response.status)
        }

    @Test
    fun `unverified buyer receives 403 EMAIL_NOT_VERIFIED on vehicle details and picture before service calls`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { false },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val vehicleResponse = client.get("/api/v1/vehicles/1") { bearerAuth(token) }
            val pictureResponse = client.get("/api/v1/vehicles/1/picture") { bearerAuth(token) }

            assertEquals(HttpStatusCode.Forbidden, vehicleResponse.status)
            assertEquals(
                "EMAIL_NOT_VERIFIED",
                Json.decodeFromString<ProblemDetails>(vehicleResponse.bodyAsText()).code,
            )
            assertEquals(HttpStatusCode.Forbidden, pictureResponse.status)
            assertEquals(
                "EMAIL_NOT_VERIFIED",
                Json.decodeFromString<ProblemDetails>(pictureResponse.bodyAsText()).code,
            )
            assertEquals(0, service.findVehicleCallCount)
            assertEquals(0, service.getVehiclePictureCallCount)
        }

    @Test
    fun `verified buyer can fetch vehicle details and picture`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            service.findVehicleResult =
                AppResult.Success(
                    Vehicle(
                        id = 1,
                        companyId = 1,
                        label = "Truck 1",
                        licensePlate = "ABC-123",
                        pictureUrl = null,
                        createdAt = Instant.now(),
                    ),
                )
            service.getVehiclePictureResult = AppResult.Success(VehiclePicture(byteArrayOf(1, 2, 3), version = 1L))
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { userId -> userId == 1L },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val vehicleResponse = client.get("/api/v1/vehicles/1") { bearerAuth(token) }
            val pictureResponse = client.get("/api/v1/vehicles/1/picture") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, vehicleResponse.status)
            assertEquals(HttpStatusCode.OK, pictureResponse.status)
            assertEquals(1, service.findVehicleCallCount)
            assertEquals(1, service.getVehiclePictureCallCount)
        }

    @Test
    fun `unverified vendor receives 403 EMAIL_NOT_VERIFIED on vehicle details and picture before service calls`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            var emailCheckCalls = 0
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = {
                                    emailCheckCalls++
                                    false
                                },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 2, role = "VENDOR")

            val vehicleResponse = client.get("/api/v1/vehicles/1") { bearerAuth(token) }
            val pictureResponse = client.get("/api/v1/vehicles/1/picture") { bearerAuth(token) }

            assertEquals(HttpStatusCode.Forbidden, vehicleResponse.status)
            assertEquals(
                "EMAIL_NOT_VERIFIED",
                Json.decodeFromString<ProblemDetails>(vehicleResponse.bodyAsText()).code,
            )
            assertEquals(HttpStatusCode.Forbidden, pictureResponse.status)
            assertEquals(
                "EMAIL_NOT_VERIFIED",
                Json.decodeFromString<ProblemDetails>(pictureResponse.bodyAsText()).code,
            )
            assertEquals(2, emailCheckCalls)
            assertEquals(0, service.findVehicleCallCount)
            assertEquals(0, service.getVehiclePictureCallCount)
        }

    @Test
    fun `fetching vehicle picture without authentication returns 401 before email check or service call`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            var emailCheckCalls = 0
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = {
                                    emailCheckCalls++
                                    false
                                },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }

            val response = client.get("/api/v1/vehicles/1/picture")

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(0, emailCheckCalls)
            assertEquals(0, service.getVehiclePictureCallCount)
        }

    @Test
    fun `unknown role is rejected with 403 FORBIDDEN on vehicle details and picture before email check`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            var emailCheckCalls = 0
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = {
                                    emailCheckCalls++
                                    false
                                },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "UNKNOWN_ROLE")

            val vehicleResponse = client.get("/api/v1/vehicles/1") { bearerAuth(token) }
            val pictureResponse = client.get("/api/v1/vehicles/1/picture") { bearerAuth(token) }

            assertEquals(HttpStatusCode.Forbidden, vehicleResponse.status)
            assertEquals("FORBIDDEN", Json.decodeFromString<ProblemDetails>(vehicleResponse.bodyAsText()).code)
            assertEquals(HttpStatusCode.Forbidden, pictureResponse.status)
            assertEquals("FORBIDDEN", Json.decodeFromString<ProblemDetails>(pictureResponse.bodyAsText()).code)
            assertEquals(0, emailCheckCalls)
            assertEquals(0, service.findVehicleCallCount)
            assertEquals(0, service.getVehiclePictureCallCount)
        }

    @Test
    fun `creating and updating a vehicle reject invalid pictureUrl with 400 VALIDATION_FAILED`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")

            val createResponse =
                postJson(
                    "/api/v1/companies/5/vehicles",
                    """{"label":"Truck","licensePlate":"ABC-123","pictureUrl":"https://127.0.0.1/a.jpg"}""",
                ) {
                    bearerAuth(token)
                }
            val patchResponse =
                patchJson(
                    "/api/v1/companies/5/vehicles/3",
                    """{"licensePlate":"ABC-123","pictureUrl":"https://metadata.google.internal/a.jpg"}""",
                ) {
                    bearerAuth(token)
                }

            assertEquals(HttpStatusCode.BadRequest, createResponse.status)
            assertEquals(
                "VALIDATION_FAILED",
                Json.decodeFromString<ProblemDetails>(createResponse.bodyAsText()).code,
            )
            assertEquals(HttpStatusCode.BadRequest, patchResponse.status)
            assertEquals(
                "VALIDATION_FAILED",
                Json.decodeFromString<ProblemDetails>(patchResponse.bodyAsText()).code,
            )
            assertEquals(0, service.createVehicleCallCount)
            assertNull(service.lastUpdateVehicleCall)
        }

    @Test
    fun `vehicle routes reject malformed path ids before calling services`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")
            val createBody = """{"label":"Truck","licensePlate":"ABC-123"}"""
            val updateBody = """{"licensePlate":"ABC-123"}"""

            val responses =
                listOf(
                    postJson("/api/v1/companies/not-an-id/vehicles", createBody) {
                        bearerAuth(token)
                        header("Idempotency-Key", UUID.randomUUID().toString())
                    },
                    patchJson("/api/v1/companies/not-an-id/vehicles/1", updateBody) { bearerAuth(token) },
                    patchJson("/api/v1/companies/1/vehicles/not-an-id", updateBody) { bearerAuth(token) },
                    client.post("/api/v1/companies/not-an-id/vehicles/1/archive") { bearerAuth(token) },
                    client.post("/api/v1/companies/1/vehicles/not-an-id/archive") { bearerAuth(token) },
                    client.get("/api/v1/companies/not-an-id/vehicles") { bearerAuth(token) },
                    client.get("/api/v1/vehicles/not-an-id") { bearerAuth(token) },
                    client.get("/api/v1/vehicles/not-an-id/picture") { bearerAuth(token) },
                    client.uploadPicture(token, "/api/v1/companies/not-an-id/vehicles/1/picture"),
                    client.uploadPicture(token, "/api/v1/companies/1/vehicles/not-an-id/picture"),
                )

            responses.forEach { response -> assertEquals(HttpStatusCode.BadRequest, response.status) }
            assertEquals(0, service.createVehicleCallCount)
            assertNull(service.lastUpdateVehicleCall)
            assertTrue(service.listCompanyVehiclesCalls.isEmpty())
            assertEquals(0, service.archiveVehicleCallCount)
            assertEquals(0, service.findVehicleCallCount)
            assertEquals(0, service.getVehiclePictureCallCount)
            assertEquals(0, service.uploadVehiclePictureCallCount)
        }

    private suspend fun io.ktor.client.HttpClient.uploadPicture(
        token: String,
        path: String,
    ) = submitFormWithBinaryData(
        url = path,
        formData =
            formData {
                append(
                    "file",
                    byteArrayOf(1, 2, 3),
                    Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                )
            },
    ) {
        bearerAuth(token)
        header("X-Photo-Consent-Attested", "true")
    }
}

class VehicleRoutesAdditionalTest {
    @Test
    fun `updating a vehicle passes route ids and validated fields to the service`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            val updatedVehicle =
                Vehicle(
                    id = 3,
                    companyId = 5,
                    label = "Updated truck",
                    licensePlate = "NEW-123",
                    pictureUrl = "/api/v1/vehicles/3/picture",
                    createdAt = Instant.now(),
                    version = 2L,
                )
            service.updateVehicleResult = AppResult.Success(updatedVehicle)
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }

            val response =
                patchJson(
                    "/api/v1/companies/5/vehicles/3",
                    """{"licensePlate":"NEW-123","pictureUrl":"/api/v1/vehicles/3/picture"}""",
                ) {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("\"v2\"", response.headers[HttpHeaders.ETag])
            assertEquals(
                VehicleRoutesTest.FakeVehicleService.UpdateVehicleCall(
                    adminUserId = 42,
                    companyId = 5,
                    vehicleId = 3,
                    licensePlate = PatchField.Value("NEW-123"),
                    pictureUrl = PatchField.Value("/api/v1/vehicles/3/picture"),
                    expectedVersion = 1L,
                ),
                service.lastUpdateVehicleCall,
            )
        }

    @Test
    fun `patching a vehicle forwards omitted and explicit null fields distinctly`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }

            val omittedPictureResponse =
                patchJson(
                    "/api/v1/companies/5/vehicles/3",
                    """{"licensePlate":"NEW-123"}""",
                ) {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }

            assertEquals(HttpStatusCode.OK, omittedPictureResponse.status)
            assertEquals(PatchField.Value("NEW-123"), service.lastUpdateVehicleCall?.licensePlate)
            assertEquals(PatchField.Omitted, service.lastUpdateVehicleCall?.pictureUrl)

            val clearPictureResponse =
                patchJson(
                    "/api/v1/companies/5/vehicles/3",
                    """{"pictureUrl":null}""",
                ) {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }

            assertEquals(HttpStatusCode.OK, clearPictureResponse.status)
            assertEquals(PatchField.Omitted, service.lastUpdateVehicleCall?.licensePlate)
            assertEquals(PatchField.Null, service.lastUpdateVehicleCall?.pictureUrl)
        }

    @Test
    fun `patching a vehicle with null licensePlate fails validation with 400`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }

            val response =
                patchJson(
                    "/api/v1/companies/5/vehicles/3",
                    """{"licensePlate":null}""",
                ) {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            val problem = Json.decodeFromString<ProblemDetails>(response.bodyAsText())
            assertEquals("VALIDATION_FAILED", problem.code)
            assertEquals(
                listOf(
                    ProblemFieldError(
                        pointer = "/licensePlate",
                        code = ValidationCodes.INVALID_VALUE,
                        detail = "licensePlate cannot be null",
                    ),
                ),
                problem.errors,
            )
            assertNull(service.lastUpdateVehicleCall)
        }

    @Test
    fun `invalid licensePlate domain error maps to 400`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            service.updateVehicleResult = AppResult.Error(VehicleError.INVALID_LICENSE_PLATE)
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }

            val response =
                patchJson(
                    "/api/v1/companies/5/vehicles/3",
                    """{"licensePlate":"NEW-123"}""",
                ) {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("INVALID_LICENSE_PLATE", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
        }

    @Test
    fun `company vehicle listings enrich drivers from the active assignment and enforce vendor access`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            service.listCompanyVehiclesResult =
                AppResult.Success(
                    listOf(
                        Vehicle(
                            id = 3,
                            companyId = 5,
                            label = "Truck 3",
                            licensePlate = "ABC-123",
                            pictureUrl = null,
                            createdAt = Instant.now(),
                        ),
                    ),
                )
            val assignments = VehicleRoutesTest.FakeVehicleAssignmentService()
            assignments.activeAssignmentForVehicle =
                VehicleAssignment(
                    id = 9,
                    vehicleId = 3,
                    vendorUserId = 77,
                    startedAt = Instant.now(),
                    locationSharingConsentedAt = Instant.now(),
                )
            val users = FakeUserService()
            users.findContactInfosByIdsResult =
                mapOf(
                    77L to
                        DriverContactInfo(
                            displayName = "Alex Vendor",
                            phoneNumber = "+3612345678",
                            whatsappNumber = "+3612345679",
                            viberNumber = null,
                            messengerUsername = "vendor.chat",
                        ),
                )
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                assignments,
                                users,
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val vendorToken = testAccessTokenFor(userId = 42, role = "VENDOR")

            val response = client.get("/api/v1/companies/5/vehicles") { bearerAuth(vendorToken) }

            assertEquals(HttpStatusCode.OK, response.status)
            val vehicle =
                Json
                    .decodeFromString<PaginatedResponseDto<CompanyVehicleResponseDto>>(response.bodyAsText())
                    .data
                    .single()
            assertEquals(VehicleAvailability.IN_USE, vehicle.availability)
            assertEquals("Alex Vendor", vehicle.currentDriverName)
            assertEquals("+3612345678", vehicle.currentDriverPhoneNumber)
            assertNotNull(vehicle.currentDriverWhatsAppLink)
            assertNull(vehicle.currentDriverViberLink)
            assertNotNull(vehicle.currentDriverMessengerLink)
            assertEquals(listOf(42L to 5L), service.listCompanyVehiclesCalls)
            assertEquals(emptyList(), assignments.findActiveForVehicleCalls)
            assertEquals(listOf(listOf(3L)), assignments.findActiveForVehiclesCalls)
            assertEquals(emptyList(), users.findContactInfoCalls)
            assertEquals(listOf(setOf(77L)), users.findContactInfosByIdsCalls)

            val buyerResponse =
                client.get("/api/v1/companies/5/vehicles") {
                    bearerAuth(testAccessTokenFor(userId = 1, role = "BUYER"))
                }
            assertEquals(HttpStatusCode.Forbidden, buyerResponse.status)
            assertEquals(listOf(42L to 5L), service.listCompanyVehiclesCalls)

            service.listCompanyVehiclesResult = AppResult.Error(VehicleError.NOT_A_MEMBER)
            val notAMemberResponse = client.get("/api/v1/companies/5/vehicles") { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.Forbidden, notAMemberResponse.status)
            assertEquals(listOf(42L to 5L, 42L to 5L), service.listCompanyVehiclesCalls)
        }

    @Test
    fun `private active company shift stays in use when all driver contacts are hidden`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            service.listCompanyVehiclesResult =
                AppResult.Success(
                    listOf(
                        Vehicle(
                            id = 3,
                            companyId = 5,
                            label = "Truck 3",
                            licensePlate = "ABC-123",
                            pictureUrl = null,
                            createdAt = Instant.now(),
                        ),
                    ),
                )
            val assignments = VehicleRoutesTest.FakeVehicleAssignmentService()
            assignments.activeAssignmentForVehicle =
                VehicleAssignment(id = 9, vehicleId = 3, vendorUserId = 77, startedAt = Instant.now())
            val users = FakeUserService()
            users.findContactInfosByIdsResult =
                mapOf(
                    77L to
                        DriverContactInfo(
                            displayName = "Sam Vendor",
                            phoneNumber = null,
                            whatsappNumber = null,
                            viberNumber = null,
                            messengerUsername = null,
                        ),
                )
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                assignments,
                                users,
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/companies/5/vehicles") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val vehicle =
                Json
                    .decodeFromString<PaginatedResponseDto<CompanyVehicleResponseDto>>(response.bodyAsText())
                    .data
                    .single()
            assertEquals(VehicleAvailability.IN_USE, vehicle.availability)
            assertEquals("Sam Vendor", vehicle.currentDriverName)
            assertNull(vehicle.currentDriverPhoneNumber)
            assertNull(vehicle.currentDriverWhatsAppLink)
            assertNull(vehicle.currentDriverViberLink)
            assertNull(vehicle.currentDriverMessengerLink)
        }

    @Test
    fun `company vehicle without an active assignment is explicitly available`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            service.listCompanyVehiclesResult =
                AppResult.Success(
                    listOf(
                        Vehicle(
                            id = 3,
                            companyId = 5,
                            label = "Truck 3",
                            licensePlate = "ABC-123",
                            pictureUrl = null,
                            createdAt = Instant.now(),
                        ),
                    ),
                )
            val assignments = VehicleRoutesTest.FakeVehicleAssignmentService()
            val users = FakeUserService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                assignments,
                                users,
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/companies/5/vehicles") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val vehicle =
                Json
                    .decodeFromString<PaginatedResponseDto<CompanyVehicleResponseDto>>(response.bodyAsText())
                    .data
                    .single()
            assertEquals(VehicleAvailability.AVAILABLE, vehicle.availability)
            assertNull(vehicle.currentDriverName)
            assertNull(vehicle.currentDriverPhoneNumber)
            assertEquals(emptyList(), assignments.findActiveForVehicleCalls)
            assertEquals(listOf(listOf(3L)), assignments.findActiveForVehiclesCalls)
            assertEquals(emptyList(), users.findContactInfoCalls)
            assertEquals(emptyList(), users.findContactInfosByIdsCalls)
        }

    @Test
    fun `a company with no active vehicles returns an empty fleet`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            val assignments = VehicleRoutesTest.FakeVehicleAssignmentService()
            val users = FakeUserService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                assignments,
                                users,
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/companies/5/vehicles") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(
                PaginatedResponseDto(data = emptyList<CompanyVehicleResponseDto>()),
                Json.decodeFromString<PaginatedResponseDto<CompanyVehicleResponseDto>>(response.bodyAsText()),
            )
            assertFalse("nextPageToken" in Json.parseToJsonElement(response.bodyAsText()).jsonObject)
            assertEquals(emptyList(), assignments.findActiveForVehicleCalls)
            assertEquals(emptyList(), assignments.findActiveForVehiclesCalls)
            assertEquals(emptyList(), users.findContactInfoCalls)
            assertEquals(emptyList(), users.findContactInfosByIdsCalls)
        }

    @Test
    fun `company vehicles pagination traverses pages with driver enrichment and rejects cross-company tokens`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            service.listCompanyVehiclesResult =
                AppResult.Success(
                    listOf(
                        Vehicle(1, 5, "Truck 1", "ABC-1", null, Instant.now()),
                        Vehicle(2, 5, "Truck 2", "ABC-2", null, Instant.now()),
                        Vehicle(3, 5, "Truck 3", "ABC-3", null, Instant.now()),
                    ),
                )
            val assignments = VehicleRoutesTest.FakeVehicleAssignmentService()
            val users = FakeUserService()
            val codec = testPaginationCursorCodec()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                assignments,
                                users,
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = codec,
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")

            val page1 = client.get("/api/v1/companies/5/vehicles?maxPageSize=2") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, page1.status)
            val dto1 = Json.decodeFromString<PaginatedResponseDto<CompanyVehicleResponseDto>>(page1.bodyAsText())
            assertEquals(listOf(1L, 2L), dto1.data.map { it.id })
            val nextToken = assertNotNull(dto1.nextPageToken)

            val page2 =
                client.get("/api/v1/companies/5/vehicles?maxPageSize=2&pageToken=$nextToken") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, page2.status)
            val dto2 = Json.decodeFromString<PaginatedResponseDto<CompanyVehicleResponseDto>>(page2.bodyAsText())
            assertEquals(listOf(3L), dto2.data.map { it.id })
            assertNull(dto2.nextPageToken)

            val crossCompany = client.get("/api/v1/companies/6/vehicles?pageToken=$nextToken") { bearerAuth(token) }
            assertEquals(HttpStatusCode.BadRequest, crossCompany.status)
            assertEquals("INVALID_PAGE_TOKEN", Json.decodeFromString<ProblemDetails>(crossCompany.bodyAsText()).code)
        }

    @Test
    fun `a duplicate vehicle plate is returned as a conflict`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            service.createVehicleResult = AppResult.Error(VehicleError.LICENSE_PLATE_TAKEN)
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }

            val response =
                postJson("/api/v1/companies/5/vehicles", """{"label":"Truck","licensePlate":"ABC-123"}""") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                    header("Idempotency-Key", UUID.randomUUID().toString())
                }

            assertEquals(HttpStatusCode.Conflict, response.status)
        }

    @Test
    fun `get vehicle emits ETag without stale 304 on If-None-Match and upload picture emits updated ETag`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            val vehicle =
                Vehicle(
                    id = 3,
                    companyId = 5,
                    label = "Truck",
                    licensePlate = "ABC-123",
                    pictureUrl = "/api/v1/vehicles/3/picture",
                    createdAt = Instant.now(),
                    version = 4L,
                )
            service.findVehicleResult = AppResult.Success(vehicle)
            service.uploadVehiclePictureResult = AppResult.Success(vehicle.copy(version = 5L))
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")

            val response =
                client.get("/api/v1/vehicles/3") {
                    bearerAuth(token)
                    header(HttpHeaders.IfNoneMatch, "\"v4\"")
                }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("\"v4\"", response.headers[HttpHeaders.ETag])

            val uploaded =
                client.submitFormWithBinaryData(
                    url = "/api/v1/companies/5/vehicles/3/picture",
                    formData =
                        formData {
                            append(
                                "file",
                                byteArrayOf(1, 2, 3),
                                Headers.build {
                                    append(HttpHeaders.ContentType, "image/jpeg")
                                    append(HttpHeaders.ContentDisposition, "filename=\"truck.jpg\"")
                                },
                            )
                        },
                ) {
                    bearerAuth(token)
                    header("X-Photo-Consent-Attested", "true")
                }
            assertEquals(HttpStatusCode.OK, uploaded.status)
            assertEquals("\"v5\"", uploaded.headers[HttpHeaders.ETag])
        }

    @Test
    fun `updating a vehicle enforces If-Match and maps stale versions to 412`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")
            val body = """{"licensePlate":"NEW-123"}"""

            val missing = patchJson("/api/v1/companies/5/vehicles/3", body) { bearerAuth(token) }
            assertEquals(HttpStatusCode.PreconditionRequired, missing.status)
            assertEquals("PRECONDITION_REQUIRED", Json.decodeFromString<ProblemDetails>(missing.bodyAsText()).code)
            assertNull(service.lastUpdateVehicleCall)

            val weak =
                patchJson("/api/v1/companies/5/vehicles/3", body) {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "W/\"v1\"")
                }
            assertEquals(HttpStatusCode.PreconditionFailed, weak.status)
            assertEquals("PRECONDITION_FAILED", Json.decodeFromString<ProblemDetails>(weak.bodyAsText()).code)
            assertNull(service.lastUpdateVehicleCall)

            service.updateVehicleResult = AppResult.Error(VehicleError.PRECONDITION_FAILED)
            val stale =
                patchJson("/api/v1/companies/5/vehicles/3", body) {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }
            assertEquals(HttpStatusCode.PreconditionFailed, stale.status)
            assertEquals("PRECONDITION_FAILED", Json.decodeFromString<ProblemDetails>(stale.bodyAsText()).code)
        }

    @Test
    fun `unverified vendor receives 403 EMAIL_NOT_VERIFIED on vehicle management and upload routes`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { false },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")

            val responses =
                listOf(
                    postJson("/api/v1/companies/5/vehicles", """{"label":"Truck 1"}""") {
                        bearerAuth(token)
                        header("Idempotency-Key", UUID.randomUUID().toString())
                    },
                    patchJson("/api/v1/companies/5/vehicles/3", """{"licensePlate":"NEW-123"}""") {
                        bearerAuth(token)
                        header(HttpHeaders.IfMatch, "\"v1\"")
                    },
                    client.post("/api/v1/companies/5/vehicles/3/archive") { bearerAuth(token) },
                    client.get("/api/v1/companies/5/vehicles") { bearerAuth(token) },
                    client.get("/api/v1/vehicles/3") { bearerAuth(token) },
                    client.get("/api/v1/vehicles/3/picture") { bearerAuth(token) },
                    client.post("/api/v1/companies/5/vehicles/3/picture") { bearerAuth(token) },
                )

            responses.forEach { response ->
                assertEquals(HttpStatusCode.Forbidden, response.status)
                assertEquals("EMAIL_NOT_VERIFIED", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            }
            assertEquals(null, service.lastUpdateVehicleCall)
        }

    @Test
    fun `picture upload preCheck rejects non-admin and malformed If-Match before buffering to temp files`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")
            val tempDir = Path.of(System.getProperty("java.io.tmpdir"))
            val before = Files.newDirectoryStream(tempDir, "mozgobolt-upload-*.tmp").use { it.toSet() }

            val malformedIfMatch =
                client.submitFormWithBinaryData(
                    url = "/api/v1/companies/5/vehicles/3/picture",
                    formData =
                        formData {
                            append(
                                "file",
                                byteArrayOf(1, 2, 3),
                                Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                            )
                        },
                ) {
                    bearerAuth(token)
                    header("X-Photo-Consent-Attested", "true")
                    header(HttpHeaders.IfMatch, "W/\"v1\"")
                }
            assertEquals(HttpStatusCode.BadRequest, malformedIfMatch.status)
            assertEquals("INVALID_IF_MATCH", Json.decodeFromString<ProblemDetails>(malformedIfMatch.bodyAsText()).code)

            service.canUploadPictureResult = VehicleError.NOT_ADMIN
            val forbidden =
                client.submitFormWithBinaryData(
                    url = "/api/v1/companies/5/vehicles/3/picture",
                    formData =
                        formData {
                            append(
                                "file",
                                byteArrayOf(1, 2, 3),
                                Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                            )
                        },
                ) {
                    bearerAuth(token)
                    header("X-Photo-Consent-Attested", "true")
                }
            assertEquals(HttpStatusCode.Forbidden, forbidden.status)
            assertEquals(0, service.uploadVehiclePictureCallCount)

            service.canUploadPictureResult = VehicleError.PRECONDITION_FAILED
            val stalePrecheck =
                client.submitFormWithBinaryData(
                    url = "/api/v1/companies/5/vehicles/3/picture",
                    formData =
                        formData {
                            append(
                                "file",
                                byteArrayOf(1, 2, 3),
                                Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                            )
                        },
                ) {
                    bearerAuth(token)
                    header("X-Photo-Consent-Attested", "true")
                    header(HttpHeaders.IfMatch, "\"v2\"")
                }
            assertEquals(HttpStatusCode.PreconditionFailed, stalePrecheck.status)
            assertEquals(2L, service.lastCanUploadExpectedVersion)
            assertEquals(0, service.uploadVehiclePictureCallCount)
            val after = Files.newDirectoryStream(tempDir, "mozgobolt-upload-*.tmp").use { it.toSet() }
            assertEquals(emptySet(), after - before)
        }

    @Test
    fun `chunked picture upload is rejected in preCheck before temp buffering once byte budget is exhausted`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                val frozenLimiter = InMemoryGcraLimiter(clockMillis = { 1_000_000L })
                frozenLimiter.tryConsume(
                    key = "$UPLOAD_BYTES_LIMIT\u0000user:42",
                    limit = UPLOAD_KIB_MAX_PER_WINDOW,
                    window = UPLOAD_KIB_WINDOW,
                    weight = UPLOAD_KIB_MAX_PER_WINDOW,
                )
                installRateLimitBackend(LocalRateLimitBackend(frozenLimiter))
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")
            val tempDir = Path.of(System.getProperty("java.io.tmpdir"))
            val before = Files.newDirectoryStream(tempDir, "mozgobolt-upload-*.tmp").use { it.toSet() }
            val chunkedBody = chunkedMultipartImageBody(byteArrayOf(1, 2, 3))
            val rateLimited =
                client.post("/api/v1/companies/5/vehicles/3/picture") {
                    bearerAuth(token)
                    header("X-Photo-Consent-Attested", "true")
                    setBody(chunkedBody)
                }

            assertEquals(HttpStatusCode.TooManyRequests, rateLimited.status)
            assertTrue(rateLimited.headers["RateLimit"].orEmpty().contains("upload-bytes-limit"))
            assertEquals(0, service.uploadVehiclePictureCallCount)
            val after = Files.newDirectoryStream(tempDir, "mozgobolt-upload-*.tmp").use { it.toSet() }
            assertEquals(emptySet(), after - before)
        }

    private fun chunkedMultipartImageBody(bytes: ByteArray): OutgoingContent.ReadChannelContent {
        val boundary = "chunked-upload-test-boundary"
        val body =
            ByteArrayOutputStream()
                .apply {
                    fun writeCrlf(line: String) {
                        write(line.toByteArray(StandardCharsets.UTF_8))
                        write('\r'.code)
                        write('\n'.code)
                    }
                    writeCrlf("--$boundary")
                    writeCrlf("""Content-Disposition: form-data; name="file"; filename="test.jpg"""")
                    writeCrlf("Content-Type: image/jpeg")
                    writeCrlf("")
                    write(bytes)
                    writeCrlf("")
                    writeCrlf("--$boundary--")
                }.toByteArray()
        return object : OutgoingContent.ReadChannelContent() {
            override val contentType = ContentType.MultiPart.FormData.withParameter("boundary", boundary)
            override val contentLength: Long? = null

            override fun readFrom() = ByteReadChannel(body)
        }
    }

    @Test
    fun `picture upload forwards valid If-Match and maps storage outage to 503 with Retry-After`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")

            val ok =
                client.submitFormWithBinaryData(
                    url = "/api/v1/companies/5/vehicles/3/picture",
                    formData =
                        formData {
                            append(
                                "file",
                                byteArrayOf(1, 2, 3),
                                Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                            )
                        },
                ) {
                    bearerAuth(token)
                    header("X-Photo-Consent-Attested", "true")
                    header(HttpHeaders.IfMatch, "\"v4\"")
                }
            assertEquals(HttpStatusCode.OK, ok.status)
            assertEquals(4L, service.lastUploadExpectedVersion)

            service.uploadVehiclePictureResult = AppResult.Error(VehicleError.PRECONDITION_FAILED)
            val conflict =
                client.submitFormWithBinaryData(
                    url = "/api/v1/companies/5/vehicles/3/picture",
                    formData =
                        formData {
                            append(
                                "file",
                                byteArrayOf(1, 2, 3),
                                Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                            )
                        },
                ) {
                    bearerAuth(token)
                    header("X-Photo-Consent-Attested", "true")
                    header(HttpHeaders.IfMatch, "\"v4\"")
                }
            assertEquals(HttpStatusCode.PreconditionFailed, conflict.status)

            service.uploadVehiclePictureResult = AppResult.Error(VehicleError.MEDIA_STORAGE_UNAVAILABLE)
            val unavailable =
                client.submitFormWithBinaryData(
                    url = "/api/v1/companies/5/vehicles/3/picture",
                    formData =
                        formData {
                            append(
                                "file",
                                byteArrayOf(1, 2, 3),
                                Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                            )
                        },
                ) {
                    bearerAuth(token)
                    header("X-Photo-Consent-Attested", "true")
                }
            assertEquals(HttpStatusCode.ServiceUnavailable, unavailable.status)
            assertEquals("5", unavailable.headers[HttpHeaders.RetryAfter])
            assertEquals(
                "MEDIA_STORAGE_UNAVAILABLE",
                Json.decodeFromString<ProblemDetails>(unavailable.bodyAsText()).code,
            )
        }

    @Test
    fun `picture upload requires X-Photo-Consent-Attested true header before buffering`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")
            val tempDir = Path.of(System.getProperty("java.io.tmpdir"))
            val before = Files.newDirectoryStream(tempDir, "mozgobolt-upload-*.tmp").use { it.toSet() }

            val missingHeader =
                client.submitFormWithBinaryData(
                    url = "/api/v1/companies/5/vehicles/3/picture",
                    formData =
                        formData {
                            append(
                                "file",
                                byteArrayOf(1, 2, 3),
                                Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                            )
                        },
                ) {
                    bearerAuth(token)
                }
            assertEquals(HttpStatusCode.BadRequest, missingHeader.status)
            assertEquals(
                "PHOTO_CONSENT_ATTESTATION_REQUIRED",
                Json.decodeFromString<ProblemDetails>(missingHeader.bodyAsText()).code,
            )

            val falseHeader =
                client.submitFormWithBinaryData(
                    url = "/api/v1/companies/5/vehicles/3/picture",
                    formData =
                        formData {
                            append(
                                "file",
                                byteArrayOf(1, 2, 3),
                                Headers.build { append(HttpHeaders.ContentDisposition, "filename=test.jpg") },
                            )
                        },
                ) {
                    bearerAuth(token)
                    header("X-Photo-Consent-Attested", "false")
                }
            assertEquals(HttpStatusCode.BadRequest, falseHeader.status)
            assertEquals(
                "PHOTO_CONSENT_ATTESTATION_REQUIRED",
                Json.decodeFromString<ProblemDetails>(falseHeader.bodyAsText()).code,
            )
            assertEquals(0, service.uploadVehiclePictureCallCount)
            val after = Files.newDirectoryStream(tempDir, "mozgobolt-upload-*.tmp").use { it.toSet() }
            assertEquals(emptySet(), after - before)
        }

    @Test
    fun `create and patch reject all external pictureUrl values and allow own picture route on patch`() =
        testApplication {
            configureTestEnvironment()
            val service = VehicleRoutesTest.FakeVehicleService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                FakeUserService(),
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")

            val externalCreate =
                postJson(
                    "/api/v1/companies/5/vehicles",
                    """{"label":"Truck","licensePlate":"ABC-123","pictureUrl":"https://cdn.example.com/a.jpg"}""",
                ) {
                    bearerAuth(token)
                    header("Idempotency-Key", UUID.randomUUID().toString())
                }
            assertEquals(HttpStatusCode.BadRequest, externalCreate.status)
            assertEquals(
                "VALIDATION_FAILED",
                Json.decodeFromString<ProblemDetails>(externalCreate.bodyAsText()).code,
            )

            val externalPatch =
                patchJson(
                    "/api/v1/companies/5/vehicles/3",
                    """{"pictureUrl":"https://cdn.example.com/a.jpg"}""",
                ) {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }
            assertEquals(HttpStatusCode.BadRequest, externalPatch.status)
            assertEquals(
                "VALIDATION_FAILED",
                Json.decodeFromString<ProblemDetails>(externalPatch.bodyAsText()).code,
            )

            val foreignSelfRoutePatch =
                patchJson(
                    "/api/v1/companies/5/vehicles/3",
                    """{"pictureUrl":"/api/v1/vehicles/999/picture"}""",
                ) {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }
            assertEquals(HttpStatusCode.BadRequest, foreignSelfRoutePatch.status)

            val ownSelfRoutePatch =
                patchJson(
                    "/api/v1/companies/5/vehicles/3",
                    """{"pictureUrl":"/api/v1/vehicles/3/picture"}""",
                ) {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }
            assertEquals(HttpStatusCode.OK, ownSelfRoutePatch.status)
            assertEquals(PatchField.Value("/api/v1/vehicles/3/picture"), service.lastUpdateVehicleCall?.pictureUrl)
        }

    @Test
    fun `live-vehicles alias route omits licensePlate and gates driver contact links by opt-in`() =
        testApplication {
            configureTestEnvironment()
            val codec = LiveVehicleAliasCodec.ephemeralFallback()
            val alias = codec.encode(vehicleId = 3L, assignmentId = 9L, asOf = Instant.now())
            val vehicle =
                Vehicle(
                    id = 3L,
                    companyId = 5L,
                    label = "Bakery Van",
                    licensePlate = "SECRET-999",
                    pictureUrl = PictureUrl.selfRoute(3L),
                    createdAt = Instant.now(),
                    version = 2L,
                )
            val service = VehicleRoutesTest.FakeVehicleService()
            val users =
                FakeUserService().apply {
                    findContactInfoResult =
                        DriverContactInfo(
                            displayName = "Alex Vendor",
                            phoneNumber = "+3612345678",
                            whatsappNumber = "+3612345678",
                            viberNumber = null,
                            messengerUsername = null,
                        )
                }
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                VehicleRoutesTest.FakeVehicleAssignmentService(),
                                users,
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                                liveVehicleAliasCodec = codec,
                            ),
                        )
                    }
                }
            }
            val buyerToken = testAccessTokenFor(userId = 1, role = "BUYER")

            // Opted-in driver contact sharing
            service.liveVehicleByAliasResult =
                AppResult.Success(
                    LiveVehicleDetails(
                        vehicle = vehicle,
                        companyName = "Mozgo Bakery",
                        assignment =
                            VehicleAssignment(
                                id = 9L,
                                vehicleId = 3L,
                                vendorUserId = 77L,
                                startedAt = Instant.now(),
                                locationSharingConsentedAt = Instant.now(),
                                driverContactSharingEnabled = true,
                            ),
                    ),
                )
            val optedInResponse = client.get("/api/v1/live-vehicles/$alias") { bearerAuth(buyerToken) }
            assertEquals(HttpStatusCode.OK, optedInResponse.status)
            val bodyText = optedInResponse.bodyAsText()
            assertFalse("licensePlate" in Json.parseToJsonElement(bodyText).jsonObject)
            assertFalse(bodyText.contains("SECRET-999"))
            val optedInDto = Json.decodeFromString<BuyerLiveVehicleResponseDto>(bodyText)
            assertEquals(alias, optedInDto.vehicleAlias)
            assertEquals("Mozgo Bakery", optedInDto.companyName)
            assertTrue(optedInDto.hasPicture)
            assertEquals("/api/v1/live-vehicles/$alias/picture", optedInDto.pictureUrl)
            assertEquals("+3612345678", optedInDto.currentDriverPhoneNumber)

            // Contact sharing disabled -> contact fields stripped to null
            service.liveVehicleByAliasResult =
                AppResult.Success(
                    LiveVehicleDetails(
                        vehicle = vehicle,
                        companyName = "Mozgo Bakery",
                        assignment =
                            VehicleAssignment(
                                id = 9L,
                                vehicleId = 3L,
                                vendorUserId = 77L,
                                startedAt = Instant.now(),
                                locationSharingConsentedAt = Instant.now(),
                                driverContactSharingEnabled = false,
                            ),
                    ),
                )
            val optedOutResponse = client.get("/api/v1/live-vehicles/$alias") { bearerAuth(buyerToken) }
            val optedOutDto = Json.decodeFromString<BuyerLiveVehicleResponseDto>(optedOutResponse.bodyAsText())
            assertNull(optedOutDto.currentDriverPhoneNumber)
            assertNull(optedOutDto.currentDriverWhatsAppLink)

            // Live alias picture
            service.liveVehiclePictureResult =
                AppResult.Success(VehiclePictureResult.Content(VehiclePicture(byteArrayOf(4, 5), version = 2L)))
            val picResponse = client.get("/api/v1/live-vehicles/$alias/picture") { bearerAuth(buyerToken) }
            assertEquals(HttpStatusCode.OK, picResponse.status)
            assertEquals(
                "attachment; filename=live-vehicle-$alias.jpg",
                picResponse.headers[HttpHeaders.ContentDisposition],
            )
            assertContentEquals(byteArrayOf(4, 5), picResponse.bodyAsText().toByteArray())

            // Unknown/malformed alias -> 404
            service.liveVehicleByAliasResult = AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/v1/live-vehicles/nothex") { bearerAuth(buyerToken) }.status,
            )
            assertEquals(
                HttpStatusCode.NotFound,
                client.get("/api/v1/live-vehicles/$alias") { bearerAuth(buyerToken) }.status,
            )
        }

    @Test
    fun `non-admin company member sees null driver details for other drivers while seeing own shift details`() =
        testApplication {
            configureTestEnvironment()
            val service =
                VehicleRoutesTest.FakeVehicleService().apply {
                    callerCompanyRole = CompanyRole.MEMBER
                    listCompanyVehiclesResult =
                        AppResult.Success(
                            listOf(
                                Vehicle(1L, 5L, "Own Van", "OWN-1", null, Instant.now()),
                                Vehicle(2L, 5L, "Peer Van", "PEER-2", null, Instant.now()),
                            ),
                        )
                }
            val assignments =
                VehicleRoutesTest.FakeVehicleAssignmentService().apply {
                    activeAssignmentsByVehicleId =
                        mapOf(
                            1L to VehicleAssignment(10L, 1L, vendorUserId = 42L, startedAt = Instant.now()),
                            2L to VehicleAssignment(20L, 2L, vendorUserId = 77L, startedAt = Instant.now()),
                        )
                }
            val users =
                FakeUserService().apply {
                    findContactInfosByIdsResult =
                        mapOf(
                            42L to
                                DriverContactInfo(
                                    displayName = "Self Driver",
                                    phoneNumber = "+3612345678",
                                    whatsappNumber = null,
                                    viberNumber = null,
                                    messengerUsername = null,
                                ),
                            77L to
                                DriverContactInfo(
                                    displayName = "Peer Driver",
                                    phoneNumber = "+3699999999",
                                    whatsappNumber = null,
                                    viberNumber = null,
                                    messengerUsername = null,
                                ),
                        )
                }
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                assignments,
                                users,
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val memberToken = testAccessTokenFor(userId = 42, role = "VENDOR")

            val response = client.get("/api/v1/companies/5/vehicles") { bearerAuth(memberToken) }
            assertEquals(HttpStatusCode.OK, response.status)
            val items =
                Json.decodeFromString<PaginatedResponseDto<CompanyVehicleResponseDto>>(response.bodyAsText()).data
            val ownVehicle = items.first { it.id == 1L }
            val peerVehicle = items.first { it.id == 2L }

            assertEquals(VehicleAvailability.IN_USE, ownVehicle.availability)
            assertEquals("Self Driver", ownVehicle.currentDriverName)
            assertEquals("+3612345678", ownVehicle.currentDriverPhoneNumber)

            assertEquals(VehicleAvailability.IN_USE, peerVehicle.availability)
            assertNull(peerVehicle.currentDriverName)
            assertNull(peerVehicle.currentDriverPhoneNumber)
            assertNull(peerVehicle.currentDriverWhatsAppLink)
            assertNull(peerVehicle.currentDriverViberLink)
            assertNull(peerVehicle.currentDriverMessengerLink)
            assertEquals(listOf(listOf(1L, 2L)), assignments.findActiveForVehiclesCalls)
            assertEquals(emptyList(), assignments.findActiveForVehicleCalls)
            assertEquals(listOf(setOf(42L)), users.findContactInfosByIdsCalls)
            assertEquals(emptyList(), users.findContactInfoCalls)
        }

    @Test
    fun `company admin sees all active drivers via a single batch lookup`() =
        testApplication {
            configureTestEnvironment()
            val service =
                VehicleRoutesTest.FakeVehicleService().apply {
                    callerCompanyRole = CompanyRole.ADMIN
                    listCompanyVehiclesResult =
                        AppResult.Success(
                            listOf(
                                Vehicle(1L, 5L, "Van 1", "VAN-1", null, Instant.now()),
                                Vehicle(2L, 5L, "Van 2", "VAN-2", null, Instant.now()),
                                Vehicle(3L, 5L, "Van 3", "VAN-3", null, Instant.now()),
                            ),
                        )
                }
            val assignments =
                VehicleRoutesTest.FakeVehicleAssignmentService().apply {
                    activeAssignmentsByVehicleId =
                        mapOf(
                            1L to VehicleAssignment(10L, 1L, vendorUserId = 42L, startedAt = Instant.now()),
                            2L to VehicleAssignment(20L, 2L, vendorUserId = 77L, startedAt = Instant.now()),
                        )
                }
            val users =
                FakeUserService().apply {
                    findContactInfosByIdsResult =
                        mapOf(
                            42L to DriverContactInfo("Admin Driver", "+3611111111", null, null, null),
                            77L to DriverContactInfo("Peer Driver", "+3622222222", null, null, null),
                        )
                }
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleRoutes(
                            VehicleRouteDependencies(
                                service,
                                assignments,
                                users,
                                FakeIdempotencyStore(),
                                isUserEmailVerified = { true },
                                paginationCursorCodec = testPaginationCursorCodec(),
                            ),
                        )
                    }
                }
            }
            val adminToken = testAccessTokenFor(userId = 42, role = "VENDOR")

            val response = client.get("/api/v1/companies/5/vehicles") { bearerAuth(adminToken) }
            assertEquals(HttpStatusCode.OK, response.status)
            val items =
                Json.decodeFromString<PaginatedResponseDto<CompanyVehicleResponseDto>>(response.bodyAsText()).data

            assertEquals(VehicleAvailability.IN_USE, items.first { it.id == 1L }.availability)
            assertEquals("Admin Driver", items.first { it.id == 1L }.currentDriverName)
            assertEquals(VehicleAvailability.IN_USE, items.first { it.id == 2L }.availability)
            assertEquals("Peer Driver", items.first { it.id == 2L }.currentDriverName)
            assertEquals(VehicleAvailability.AVAILABLE, items.first { it.id == 3L }.availability)
            assertNull(items.first { it.id == 3L }.currentDriverName)
            assertEquals(listOf(listOf(1L, 2L, 3L)), assignments.findActiveForVehiclesCalls)
            assertEquals(emptyList(), assignments.findActiveForVehicleCalls)
            assertEquals(listOf(setOf(42L, 77L)), users.findContactInfosByIdsCalls)
            assertEquals(emptyList(), users.findContactInfoCalls)
        }
}
