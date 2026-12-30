/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.messaging.NoOpMessageRelay
import com.mozgobolt.core.data.security.DpopProofVerifier
import com.mozgobolt.core.data.security.InMemoryDpopReplayCache
import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.di.ApplicationLifecycleState
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.messaging.MessageRelay
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.JoinedAtIdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.security.DpopVerifier
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.RuntimeExecutionDispatchers
import com.mozgobolt.core.modules.plugin.LocalRateLimitBackend
import com.mozgobolt.core.modules.plugin.NoOpSseConnectionLeaseStore
import com.mozgobolt.core.modules.plugin.RateLimitBackend
import com.mozgobolt.core.modules.plugin.SseConnectionLeaseStore
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.testPaginationCursorCodec
import com.mozgobolt.feature.company.domain.CompanyExportService
import com.mozgobolt.feature.company.domain.CompanyService
import com.mozgobolt.feature.company.domain.model.Company
import com.mozgobolt.feature.company.domain.model.CompanyDataExport
import com.mozgobolt.feature.company.domain.model.CompanyDetail
import com.mozgobolt.feature.company.domain.model.CompanyError
import com.mozgobolt.feature.company.domain.model.CompanyMemberSummary
import com.mozgobolt.feature.company.domain.model.CompanyMembershipSummary
import com.mozgobolt.feature.company.domain.model.UpdateCompanyCommand
import com.mozgobolt.feature.companyFavorite.domain.CompanyFavoriteService
import com.mozgobolt.feature.companyFavorite.domain.model.CompanyFavorite
import com.mozgobolt.feature.companyFavorite.domain.model.CompanyFavoriteError
import com.mozgobolt.feature.compliance.domain.ComplianceService
import com.mozgobolt.feature.compliance.domain.PrivacyRightsService
import com.mozgobolt.feature.compliance.domain.model.ComplianceError
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import com.mozgobolt.feature.compliance.domain.model.ConsentRecord
import com.mozgobolt.feature.compliance.domain.model.CurrentConsentState
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentVersion
import com.mozgobolt.feature.compliance.domain.model.PersonalDataExport
import com.mozgobolt.feature.compliance.domain.model.PrivacyExportScope
import com.mozgobolt.feature.compliance.domain.model.PrivacyRightsError
import com.mozgobolt.feature.compliance.domain.model.RecordConsentCommand
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallation
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationError
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.moderation.domain.ModerationService
import com.mozgobolt.feature.moderation.domain.model.ContentReport
import com.mozgobolt.feature.moderation.domain.model.ModerationError
import com.mozgobolt.feature.moderation.domain.model.SubmitContentReportCommand
import com.mozgobolt.feature.savedLocation.domain.SavedLocationService
import com.mozgobolt.feature.savedLocation.domain.model.SavedLocationError
import com.mozgobolt.feature.savedLocation.domain.model.UserSavedLocation
import com.mozgobolt.feature.sync.data.DisabledPubNubSyncService
import com.mozgobolt.feature.sync.domain.PubNubSyncService
import com.mozgobolt.feature.sync.domain.SyncEventHub
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncHint
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.user.domain.PreparedAccountOperations
import com.mozgobolt.feature.user.domain.TotpMfaService
import com.mozgobolt.feature.user.domain.UserService
import com.mozgobolt.feature.user.domain.UserSessionService
import com.mozgobolt.feature.user.domain.model.CurrentUserProfile
import com.mozgobolt.feature.user.domain.model.MfaError
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionStatus
import com.mozgobolt.feature.user.domain.model.SecondFactorVerificationResult
import com.mozgobolt.feature.user.domain.model.TotpConfirmResult
import com.mozgobolt.feature.user.domain.model.TotpSetupResult
import com.mozgobolt.feature.user.domain.model.UserContactInfo
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.routing.FakeUserService
import com.mozgobolt.feature.user.routing.FakeUserSessionService
import com.mozgobolt.feature.vehicle.domain.LiveVehicleQueryService
import com.mozgobolt.feature.vehicle.domain.VehicleService
import com.mozgobolt.feature.vehicle.domain.model.LiveVehicleDetails
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehiclePicture
import com.mozgobolt.feature.vehicle.domain.model.VehiclePictureResult
import com.mozgobolt.feature.vehicle.domain.model.VehicleUpdate
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleShiftPauseService
import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingHub
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingService
import com.mozgobolt.feature.vehiclePing.domain.model.PingError
import com.mozgobolt.feature.vehiclePing.domain.model.VehiclePingOutcome
import com.mozgobolt.feature.vehiclePing.service.InMemoryVehiclePingHub
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingService
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryDispatchPlan
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryError
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryPoint
import com.mozgobolt.feature.vehicleTracking.service.H3CellIndexer
import com.mozgobolt.feature.vehicleTracking.service.InMemoryVehicleLocationHub
import com.mozgobolt.loadtest.forwardedFor
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class RoutingWiringTest {
    @Test
    fun `every feature's routes are actually registered on the real routing tree`() =
        testApplication {
            configureWiredTestApplication()

            val protectedGetPaths =
                listOf(
                    "/api/v1/sync",
                    "/api/v1/sync/pubnub-access",
                    "/api/v1/auth/me",
                    "/api/v1/companies",
                    "/api/v1/companies/1",
                    "/api/v1/companies/1/export",
                    "/api/v1/companies/1/vehicles",
                    "/api/v1/vehicles/1",
                    "/api/v1/vehicles/1/picture",
                    "/api/v1/live-vehicles/0123456789abcdef",
                    "/api/v1/live-vehicles/0123456789abcdef/picture",
                    "/api/v1/companies/1/members",
                    "/api/v1/favorites",
                    "/api/v1/saved-locations",
                    "/api/v1/legal/impresszum",
                    "/api/v1/legal/terms",
                    "/api/v1/legal/documents/current",
                    "/api/v1/consents",
                    "/api/v1/companies/1/tracking-notice",
                    "/api/v1/privacy/export",
                )

            val protectedDeletePaths =
                listOf(
                    "/api/v1/device-installations/1",
                    "/api/v1/consents/PROXIMITY_ALERTS",
                    "/api/v1/vehicles/assignments/1/location-history",
                    "/api/v1/privacy/restriction",
                )

            protectedGetPaths.forEach { path ->
                val response = client.get(path)
                assertNotEquals(HttpStatusCode.NotFound, response.status, "expected $path to be a registered route")
                assertTrue(
                    response.status.value < HttpStatusCode.InternalServerError.value,
                    "expected $path not to fail with 5xx, got ${response.status}",
                )
            }

            val protectedPostPaths =
                listOf(
                    "/api/v1/companies",
                    "/api/v1/companies/join",
                    "/api/v1/companies/1/invite-code/regenerate",
                    "/api/v1/companies/1/vehicles",
                    "/api/v1/companies/1/vehicles/1/archive",
                    "/api/v1/companies/1/vehicles/1/picture",
                    "/api/v1/companies/1/members/1/promote",
                    "/api/v1/companies/1/members/1/demote",
                    "/api/v1/companies/1/favorite",
                    "/api/v1/saved-locations",
                    "/api/v1/vehicles/1/link",
                    "/api/v1/vehicles/1/unlink",
                    "/api/v1/vehicles/1/assignments/end-active",
                    "/api/v1/vehicles/assignments/me/pause",
                    "/api/v1/vehicles/assignments/me/resume",
                    "/api/v1/vehicle-tracking/telemetry",
                    "/api/v1/vehicles/1/ping",
                    "/api/v1/device-installations",
                    "/api/v1/device-installations/unregister",
                    "/api/v1/consents",
                    "/api/v1/companies/1/tracking-notice/acknowledge",
                    "/api/v1/privacy/restriction",
                )

            protectedPostPaths.forEach { path ->
                val response = client.post(path)
                assertNotEquals(HttpStatusCode.NotFound, response.status, "expected $path to be a registered route")
                assertTrue(
                    response.status.value < HttpStatusCode.InternalServerError.value,
                    "expected $path not to fail with 5xx, got ${response.status}",
                )
            }

            val publicPostPaths = listOf("/api/v1/moderation/reports")
            publicPostPaths.forEach { path ->
                val response = client.post(path)
                assertNotEquals(HttpStatusCode.NotFound, response.status, "expected $path to be a registered route")
                assertTrue(
                    response.status.value < HttpStatusCode.InternalServerError.value,
                    "expected $path not to fail with 5xx, got ${response.status}",
                )
            }

            protectedDeletePaths.forEach { path ->
                val response = client.delete(path)
                assertNotEquals(HttpStatusCode.NotFound, response.status, "expected $path to be a registered route")
                assertTrue(
                    response.status.value < HttpStatusCode.InternalServerError.value,
                    "expected $path not to fail with 5xx, got ${response.status}",
                )
            }

            val openApi =
                javaClass.classLoader
                    .getResourceAsStream("openapi/documentation.json")
                    ?.bufferedReader()
                    ?.use { it.readText() }
                    ?: error("OpenAPI document is missing from the test runtime classpath")
            val documentedOperations =
                Json
                    .parseToJsonElement(openApi)
                    .jsonObject
                    .getValue("paths")
                    .jsonObject
                    .filterKeys { it.startsWith("/api/v1/") }
                    .flatMap { (path, operations) ->
                        operations.jsonObject.keys
                            .filter(OPENAPI_HTTP_METHODS::containsKey)
                            .map { method -> path to method }
                    }

            assertEquals(
                IMPLEMENTED_API_OPERATIONS,
                documentedOperations.map { (path, method) -> "$method $path" }.toSet(),
                "Update the API contract snapshot when routes are added or removed",
            )

            documentedOperations.forEachIndexed { index, (pathTemplate, methodName) ->
                val path = pathTemplate.replace(OPENAPI_PATH_PARAMETER, "1")
                val response =
                    client.request(path) {
                        method = OPENAPI_HTTP_METHODS.getValue(methodName)
                        header("X-Forwarded-For", forwardedFor("192.0.2.${index + 1}"))
                    }
                assertNotEquals(
                    HttpStatusCode.NotFound,
                    response.status,
                    "OpenAPI documents $methodName $pathTemplate, but no matching route is registered",
                )
                assertTrue(
                    response.status.value < HttpStatusCode.InternalServerError.value,
                    "OpenAPI route $methodName $pathTemplate failed with ${response.status}",
                )
            }

            val securityTxtResponse = client.get("/.well-known/security.txt")
            assertEquals(HttpStatusCode.OK, securityTxtResponse.status)

            val unknownApiRoute = client.get("/api/v1/not-a-route")
            assertEquals(HttpStatusCode.NotFound, unknownApiRoute.status)
            assertEquals(true, unknownApiRoute.bodyAsText().contains("NOT_FOUND"))
        }

    @Test
    fun `unverified sessions retain auth lifecycle access while operational routes return 403 EMAIL_NOT_VERIFIED`() =
        testApplication {
            val unverifiedProfile =
                CurrentUserProfile(
                    id = 7L,
                    email = "unverified@example.com",
                    name = "Unverified User",
                    role = UserRole.VENDOR,
                    emailVerified = false,
                    contactInfo = UserContactInfo(null, true, null, true, null, true, null, true),
                )
            configureWiredTestApplication { userService ->
                userService.findCurrentUserResult = unverifiedProfile
            }

            val vendorToken = testAccessTokenFor(userId = 7L, role = "VENDOR")
            val buyerToken = testAccessTokenFor(userId = 7L, role = "BUYER")
            val runtimePassword = UUID.randomUUID().toString()

            assertEquals(
                HttpStatusCode.OK,
                client.get("/api/v1/auth/me") { bearerAuth(vendorToken) }.status,
            )
            assertEquals(
                HttpStatusCode.NoContent,
                client.post("/api/v1/auth/resend-verification") { bearerAuth(vendorToken) }.status,
            )
            assertEquals(
                HttpStatusCode.NoContent,
                client.post("/api/v1/auth/logout") { bearerAuth(vendorToken) }.status,
            )
            assertEquals(
                HttpStatusCode.NoContent,
                client.post("/api/v1/auth/logout-all") { bearerAuth(vendorToken) }.status,
            )
            assertEquals(
                HttpStatusCode.NoContent,
                client
                    .post("/api/v1/auth/delete-account") {
                        bearerAuth(vendorToken)
                        contentType(ContentType.Application.Json)
                        setBody("""{"currentPassword":"$runtimePassword"}""")
                    }.status,
            )

            val operationalPaths =
                listOf(
                    client.get("/api/v1/companies") { bearerAuth(vendorToken) },
                    client.get("/api/v1/vehicles/assignments/me") { bearerAuth(vendorToken) },
                    client.get("/api/v1/sync") { bearerAuth(buyerToken) },
                    client.get("/api/v1/favorites") { bearerAuth(buyerToken) },
                    client.get("/api/v1/saved-locations") { bearerAuth(buyerToken) },
                    client.patch("/api/v1/users/me/contact-info") {
                        bearerAuth(buyerToken)
                        contentType(ContentType.Application.Json)
                        setBody("""{"phoneNumber":"+36301234567"}""")
                    },
                )
            operationalPaths.forEach { response ->
                assertEquals(HttpStatusCode.Forbidden, response.status)
                assertEquals("EMAIL_NOT_VERIFIED", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            }
        }
}

internal fun ApplicationTestBuilder.configureWiredTestApplication(
    configureUserService: (FakeUserService) -> Unit = {},
) {
    configureTestEnvironment()
    application {
        installTestModules()
        dependencies {
            provide<AppConfig> {
                AppConfig(
                    database =
                        AppConfig.Database(
                            url = "jdbc:postgresql://localhost:5432/test",
                            user = "test",
                            password = "",
                        ),
                    jwt = AppConfig.Jwt(secret = "", issuer = "test", audience = "test"),
                    security = AppConfig.Security(passwordPepper = ""),
                    cors = AppConfig.Cors(),
                    email = AppConfig.Email(),
                )
            }
            val fakeUserService = FakeUserService().also(configureUserService)
            provide<UserService> { fakeUserService }
            provide<PreparedAccountOperations> { fakeUserService }
            provide<UserSessionService> { FakeUserSessionService() }
            provide<DpopVerifier> { DpopProofVerifier(InMemoryDpopReplayCache()) }
            provide<TotpMfaService> {
                object : TotpMfaService {
                    override suspend fun setupTotp(
                        userId: Long,
                        currentPassword: String,
                    ): AppResult<TotpSetupResult, MfaError> = AppResult.Error(MfaError.INVALID_CREDENTIALS)

                    override suspend fun confirmTotp(
                        userId: Long,
                        totpCode: String,
                    ): AppResult<TotpConfirmResult, MfaError> = AppResult.Error(MfaError.MFA_SETUP_NOT_STARTED)

                    override suspend fun disableTotp(
                        userId: Long,
                        currentPassword: String,
                        totpCode: String?,
                        recoveryCode: String?,
                    ): AppResult<Unit, MfaError> = AppResult.Error(MfaError.MFA_NOT_ENABLED)

                    override suspend fun verifySecondFactorInActiveTx(
                        userId: Long,
                        totpCode: String?,
                        recoveryCode: String?,
                        databaseNow: java.time.Instant,
                    ): SecondFactorVerificationResult = SecondFactorVerificationResult.NotRequired
                }
            }
            provide<SyncService> { FakeSyncService() }
            provide<SyncEventHub> { FakeSyncEventHub() }
            provide<PubNubSyncService> { DisabledPubNubSyncService() }
            provide<CompanyService> { FakeCompanyService() }
            provide<CompanyExportService> { FakeCompanyExportService() }
            provide<CompanyFavoriteService> { FakeCompanyFavoriteService() }
            provide<ComplianceService> { FakeComplianceService() }
            provide<ModerationService> { FakeModerationService() }
            provide<PrivacyRightsService> { FakePrivacyRightsService() }
            provide<SavedLocationService> { FakeSavedLocationService() }
            val fakeVehicleService = FakeVehicleService()
            provide<VehicleService> { fakeVehicleService }
            provide<LiveVehicleQueryService> { fakeVehicleService }
            val fakeVehicleAssignmentService = FakeVehicleAssignmentService()
            provide<VehicleAssignmentService> { fakeVehicleAssignmentService }
            provide<VehicleShiftPauseService> { fakeVehicleAssignmentService }
            provide<VehicleLocationHub> { InMemoryVehicleLocationHub(H3CellIndexer()) }
            provide<LiveVehicleAliasCodec> { LiveVehicleAliasCodec.ephemeralFallback() }
            provide<VehicleTrackingService> { FakeVehicleTrackingService() }
            provide<VehiclePingService> { FakeVehiclePingService() }
            provide<VehiclePingHub> { InMemoryVehiclePingHub() }
            provide<DeviceInstallationService> { FakeDeviceInstallationService() }
            provide<IdempotencyStore> { FakeIdempotencyStore() }
            provide<PaginationCursorCodec> { testPaginationCursorCodec() }
            provide<TransactionalRunner> { FakeTransactionalRunner() }
            provide<DataSource> { stubReadyDataSource() }
            provide<RuntimeExecutionDispatchers> {
                RuntimeExecutionDispatchers(
                    database = Dispatchers.IO,
                    passwordHashing = Dispatchers.Default,
                    imageProcessing = Dispatchers.Default,
                )
            }
            provide<ApplicationLifecycleState> { ApplicationLifecycleState().apply { markStarted() } }
            provide<MessageRelay> { NoOpMessageRelay() }
            provide<RateLimitBackend> { LocalRateLimitBackend() }
            provide<SseConnectionLeaseStore> { NoOpSseConnectionLeaseStore }
        }
        configureRouting()
    }
}

private fun stubReadyDataSource(): DataSource {
    val connection =
        Proxy.newProxyInstance(
            Connection::class.java.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "isValid" -> true
                "close" -> Unit
                else -> null
            }
        } as Connection
    return Proxy.newProxyInstance(
        DataSource::class.java.classLoader,
        arrayOf(DataSource::class.java),
    ) { _, method, _ ->
        if (method.name == "getConnection") connection else null
    } as DataSource
}

private val OPENAPI_HTTP_METHODS =
    mapOf(
        "get" to HttpMethod.Get,
        "post" to HttpMethod.Post,
        "put" to HttpMethod.Put,
        "patch" to HttpMethod.Patch,
        "delete" to HttpMethod.Delete,
    )
private val OPENAPI_PATH_PARAMETER = Regex("\\{[^}]+}")
private val IMPLEMENTED_API_OPERATIONS =
    setOf(
        "post /api/v1/auth/register",
        "post /api/v1/auth/login",
        "get /api/v1/auth/me",
        "post /api/v1/auth/refresh",
        "post /api/v1/auth/verify-email",
        "post /api/v1/auth/password-reset/request",
        "post /api/v1/auth/password-reset/validate",
        "post /api/v1/auth/password-reset/confirm",
        "post /api/v1/auth/logout",
        "post /api/v1/auth/logout-all",
        "get /api/v1/auth/sessions",
        "delete /api/v1/auth/sessions/{familyId}",
        "post /api/v1/auth/mfa/totp/setup",
        "post /api/v1/auth/mfa/totp/confirm",
        "post /api/v1/auth/mfa/totp/disable",
        "post /api/v1/auth/delete-account",
        "post /api/v1/auth/resend-verification",
        "patch /api/v1/users/me/contact-info",
        "get /api/v1/companies",
        "post /api/v1/companies",
        "post /api/v1/companies/join",
        "get /api/v1/companies/{id}",
        "get /api/v1/companies/{id}/export",
        "patch /api/v1/companies/{id}",
        "delete /api/v1/companies/{id}",
        "get /api/v1/companies/{id}/invite-code",
        "post /api/v1/companies/{id}/invite-code/regenerate",
        "get /api/v1/companies/{id}/members",
        "post /api/v1/companies/{id}/members/{userId}/promote",
        "post /api/v1/companies/{id}/members/{userId}/demote",
        "delete /api/v1/companies/{id}/members/{userId}",
        "delete /api/v1/companies/{id}/members/me",
        "post /api/v1/companies/{id}/favorite",
        "delete /api/v1/companies/{id}/favorite",
        "get /api/v1/favorites",
        "post /api/v1/companies/{id}/vehicles",
        "get /api/v1/companies/{id}/vehicles",
        "patch /api/v1/companies/{companyId}/vehicles/{id}",
        "post /api/v1/companies/{companyId}/vehicles/{id}/archive",
        "post /api/v1/companies/{companyId}/vehicles/{id}/picture",
        "get /api/v1/vehicles/assignments/me",
        "post /api/v1/vehicles/assignments/me/pause",
        "post /api/v1/vehicles/assignments/me/resume",
        "delete /api/v1/vehicles/assignments/{id}/location-history",
        "get /api/v1/vehicles/{id}",
        "get /api/v1/vehicles/{id}/picture",
        "get /api/v1/live-vehicles/{vehicleAlias}",
        "get /api/v1/live-vehicles/{vehicleAlias}/picture",
        "post /api/v1/vehicles/{id}/link",
        "post /api/v1/vehicles/{id}/unlink",
        "post /api/v1/vehicles/{id}/assignments/end-active",
        "post /api/v1/vehicle-tracking/telemetry",
        "get /api/v1/vehicle-tracking/live",
        "post /api/v1/vehicles/{id}/ping",
        "get /api/v1/vehicle-tracking/pings/live",
        "post /api/v1/device-installations",
        "post /api/v1/device-installations/unregister",
        "delete /api/v1/device-installations/{id}",
        "post /api/v1/saved-locations",
        "get /api/v1/saved-locations",
        "delete /api/v1/saved-locations/{id}",
        "get /api/v1/sync",
        "get /api/v1/sync/pubnub-access",
        "get /api/v1/sync/live",
        "get /api/v1/legal/impresszum",
        "get /api/v1/legal/terms",
        "get /api/v1/legal/documents/current",
        "get /api/v1/consents",
        "post /api/v1/consents",
        "delete /api/v1/consents/{purposeCode}",
        "get /api/v1/companies/{companyId}/tracking-notice",
        "post /api/v1/companies/{companyId}/tracking-notice/acknowledge",
        "get /api/v1/privacy/export",
        "post /api/v1/privacy/restriction",
        "delete /api/v1/privacy/restriction",
        "post /api/v1/moderation/reports",
    )

private class FakeSyncEventHub : SyncEventHub {
    override fun publish(
        userId: Long,
        eventId: Long,
        originDeviceId: String?,
    ) = Unit

    override fun subscribe(userId: Long): Flow<SyncHint> = emptyFlow()
}

private class FakeCompanyService : CompanyService {
    override suspend fun createCompany(
        creatorUserId: Long,
        name: String,
    ): AppResult<Company, CompanyError> = AppResult.Error(CompanyError.NOT_A_MEMBER)

    override suspend fun getCompany(
        userId: Long,
        companyId: Long,
    ): AppResult<CompanyDetail, CompanyError> = AppResult.Error(CompanyError.NOT_A_MEMBER)

    override suspend fun joinCompany(
        userId: Long,
        inviteCode: String,
    ): AppResult<Company, CompanyError> = AppResult.Error(CompanyError.INVALID_INVITE_CODE)

    override suspend fun updateCompany(command: UpdateCompanyCommand): AppResult<Company, CompanyError> =
        AppResult.Error(CompanyError.NOT_ADMIN)

    override suspend fun deleteCompany(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<Unit, CompanyError> = AppResult.Error(CompanyError.NOT_ADMIN)

    override suspend fun regenerateInviteCode(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<Company, CompanyError> = AppResult.Error(CompanyError.NOT_ADMIN)

    override suspend fun getCurrentInviteCode(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<String, CompanyError> = AppResult.Error(CompanyError.NOT_ADMIN)

    override suspend fun listMembers(
        userId: Long,
        companyId: Long,
        maxPageSize: Int,
        cursor: JoinedAtIdKeysetCursor?,
    ): AppResult<PageResult<CompanyMemberSummary>, CompanyError> = AppResult.Error(CompanyError.NOT_A_MEMBER)

    override suspend fun listCompaniesForUser(
        userId: Long,
        maxPageSize: Int,
        cursor: JoinedAtIdKeysetCursor?,
    ): AppResult<PageResult<CompanyMembershipSummary>, CompanyError> =
        AppResult.Success(PageResult(emptyList(), hasMore = false))

    override suspend fun promoteMember(
        adminUserId: Long,
        companyId: Long,
        targetUserId: Long,
    ): AppResult<Unit, CompanyError> = AppResult.Error(CompanyError.NOT_ADMIN)

    override suspend fun demoteMember(
        adminUserId: Long,
        companyId: Long,
        targetUserId: Long,
    ): AppResult<Unit, CompanyError> = AppResult.Error(CompanyError.NOT_ADMIN)

    override suspend fun removeMember(
        adminUserId: Long,
        companyId: Long,
        targetUserId: Long,
    ): AppResult<Unit, CompanyError> = AppResult.Error(CompanyError.NOT_ADMIN)

    override suspend fun leaveCompany(
        userId: Long,
        companyId: Long,
    ): AppResult<Unit, CompanyError> = AppResult.Error(CompanyError.NOT_A_MEMBER)
}

private class FakeCompanyExportService : CompanyExportService {
    override suspend fun exportCompanyData(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<CompanyDataExport, CompanyError> = AppResult.Error(CompanyError.COMPANY_NOT_FOUND)
}

private class FakeCompanyFavoriteService : CompanyFavoriteService {
    override suspend fun favoriteCompany(
        userId: Long,
        companyId: Long,
    ): AppResult<Unit, CompanyFavoriteError> = AppResult.Error(CompanyFavoriteError.COMPANY_NOT_FOUND)

    override suspend fun unfavoriteCompany(
        userId: Long,
        companyId: Long,
    ): AppResult<Unit, CompanyFavoriteError> = AppResult.Success(Unit)

    override suspend fun listFavorites(
        userId: Long,
        maxPageSize: Int,
        cursor: IdKeysetCursor?,
    ): PageResult<CompanyFavorite> = PageResult(emptyList(), hasMore = false)
}

private class FakeSavedLocationService : SavedLocationService {
    override suspend fun createSavedLocation(
        userId: Long,
        label: String,
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): AppResult<UserSavedLocation, SavedLocationError> =
        AppResult.Success(
            UserSavedLocation(
                id = 1L,
                userId = userId,
                label = label,
                latitude = latitude,
                longitude = longitude,
                radiusKm = radiusKm,
                createdAt = Instant.now(),
            ),
        )

    override suspend fun listSavedLocations(
        userId: Long,
        maxPageSize: Int,
        cursor: IdKeysetCursor?,
    ): PageResult<UserSavedLocation> = PageResult(emptyList(), hasMore = false)

    override suspend fun deleteSavedLocation(
        userId: Long,
        savedLocationId: Long,
    ): AppResult<Unit, SavedLocationError> = AppResult.Error(SavedLocationError.NOT_FOUND)
}

private class FakeVehicleService :
    VehicleService,
    LiveVehicleQueryService {
    override suspend fun findLiveVehicleByAlias(
        alias: String,
        codec: LiveVehicleAliasCodec,
    ): AppResult<LiveVehicleDetails, VehicleError> = AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)

    override suspend fun getLiveVehiclePictureByAlias(
        alias: String,
        codec: LiveVehicleAliasCodec,
        isNotModified: (Long) -> Boolean,
    ): AppResult<VehiclePictureResult, VehicleError> = AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)

    override suspend fun createVehicle(
        adminUserId: Long,
        companyId: Long,
        label: String,
        licensePlate: String,
        pictureUrl: String?,
    ): AppResult<Vehicle, VehicleError> = AppResult.Error(VehicleError.NOT_A_MEMBER)

    override suspend fun updateVehicle(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        update: VehicleUpdate,
        expectedVersion: Long,
    ): AppResult<Vehicle, VehicleError> = AppResult.Error(VehicleError.NOT_A_MEMBER)

    override suspend fun listCompanyVehicles(
        userId: Long,
        companyId: Long,
        maxPageSize: Int,
        cursor: IdKeysetCursor?,
    ): AppResult<PageResult<Vehicle>, VehicleError> = AppResult.Error(VehicleError.NOT_A_MEMBER)

    override suspend fun findVehicle(vehicleId: Long): AppResult<Vehicle, VehicleError> =
        AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)

    override suspend fun archiveVehicle(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
    ): AppResult<Unit, VehicleError> = AppResult.Error(VehicleError.NOT_A_MEMBER)

    override suspend fun uploadVehiclePicture(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        file: Path,
        expectedVersion: Long?,
    ): AppResult<Vehicle, VehicleError> = AppResult.Error(VehicleError.NOT_A_MEMBER)

    override suspend fun getVehiclePictureForViewer(
        viewerUserId: Long,
        vehicleId: Long,
    ): AppResult<VehiclePicture, VehicleError> = AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
}

private class FakeVehicleAssignmentService :
    VehicleAssignmentService,
    VehicleShiftPauseService {
    override suspend fun pauseActiveAssignment(
        vendorUserId: Long,
    ): AppResult<VehicleAssignment, VehicleAssignmentError> =
        AppResult.Error(VehicleAssignmentError.NO_ACTIVE_ASSIGNMENT)

    override suspend fun resumeActiveAssignment(
        vendorUserId: Long,
    ): AppResult<VehicleAssignment, VehicleAssignmentError> =
        AppResult.Error(VehicleAssignmentError.NO_ACTIVE_ASSIGNMENT)

    override suspend fun link(
        vendorUserId: Long,
        vehicleId: Long,
        sessionFamilyId: String,
        shareLocationWithCustomers: Boolean,
        expectedCurrentAssignmentId: Long?,
        actorCapacity: DriverActorCapacity,
        driverContactSharingEnabled: Boolean,
    ): AppResult<VehicleAssignment, VehicleAssignmentError> = AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND)

    override suspend fun unlink(
        vendorUserId: Long,
        vehicleId: Long,
    ): AppResult<Unit, VehicleAssignmentError> = AppResult.Error(VehicleAssignmentError.NOT_LINKED)

    override suspend fun endActiveAssignment(
        adminUserId: Long,
        vehicleId: Long,
    ): AppResult<Unit, VehicleAssignmentError> = AppResult.Error(VehicleAssignmentError.NOT_ADMIN)

    override suspend fun endActiveAssignmentForVendorInCompany(
        vendorUserId: Long,
        companyId: Long,
    ) = null

    override suspend fun endAllActiveAssignmentsForCompany(companyId: Long) = emptyList<VehicleAssignment>()

    override suspend fun findAllForCompany(companyId: Long) = emptyList<VehicleAssignment>()

    override fun notifyEndedAssignments(assignments: List<VehicleAssignment>) = Unit

    override suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment? = null

    override suspend fun findActiveDetailsForVendor(
        vendorUserId: Long,
        sessionFamilyId: String?,
    ): ActiveVehicleAssignment? = null

    override suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment? = null
}

private class FakeVehicleTrackingService : VehicleTrackingService {
    override suspend fun prepareTelemetry(
        vendorUserId: Long,
        sessionFamilyId: String,
        points: List<TelemetryPoint>,
    ): AppResult<TelemetryDispatchPlan, TelemetryError> = AppResult.Error(TelemetryError.NOT_LINKED_TO_VEHICLE)

    override suspend fun publishTelemetry(plan: TelemetryDispatchPlan) = Unit
}

private class FakeVehiclePingService : VehiclePingService {
    override suspend fun ping(
        buyerUserId: Long,
        vehicleId: Long,
        latitude: Double,
        longitude: Double,
    ): AppResult<VehiclePingOutcome, PingError> = AppResult.Error(PingError.VEHICLE_NOT_FOUND)

    override suspend fun dispatchPing(outcome: VehiclePingOutcome) = Unit
}

private class FakeDeviceInstallationService : DeviceInstallationService {
    override suspend fun registerInstallation(
        userId: Long,
        installationId: String,
        platform: DevicePlatform,
    ): AppResult<DeviceInstallation, DeviceInstallationError> =
        AppResult.Success(DeviceInstallation(1L, userId, installationId, platform, Instant.now(), Instant.now()))

    override suspend fun unregisterInstallation(
        userId: Long,
        installationId: String,
    ): AppResult<Unit, DeviceInstallationError> = AppResult.Success(Unit)

    override suspend fun unregisterInstallationById(
        userId: Long,
        id: Long,
    ): AppResult<Unit, DeviceInstallationError> = AppResult.Success(Unit)

    override suspend fun sendPush(
        userId: Long,
        data: Map<String, String>,
    ) = Unit
}

private class FakeTransactionalRunner : TransactionalRunner {
    override suspend fun <T> transactional(block: suspend () -> T): T = block()

    override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T = block().value
}

private class FakeComplianceService : ComplianceService {
    override suspend fun listCurrentDocuments(language: String?): List<LegalDocumentVersion> = emptyList()

    override suspend fun listUserConsents(userId: Long): List<CurrentConsentState> = emptyList()

    override suspend fun recordConsent(command: RecordConsentCommand): AppResult<ConsentRecord, ComplianceError> =
        AppResult.Error(ComplianceError.DOCUMENT_VERSION_NOT_FOUND)

    override suspend fun withdrawConsent(
        userId: Long,
        purpose: ConsentPurpose,
        uiSurface: String,
    ): AppResult<ConsentRecord, ComplianceError> = AppResult.Error(ComplianceError.DOCUMENT_VERSION_NOT_FOUND)
}

private class FakePrivacyRightsService : PrivacyRightsService {
    override suspend fun exportPersonalData(
        userId: Long,
        scope: PrivacyExportScope,
    ): AppResult<PersonalDataExport, PrivacyRightsError> = AppResult.Error(PrivacyRightsError.USER_NOT_FOUND)

    override suspend fun requestRestriction(
        userId: Long,
        state: ProcessingRestrictionState,
        reason: String?,
    ): AppResult<ProcessingRestrictionStatus, PrivacyRightsError> = AppResult.Error(PrivacyRightsError.USER_NOT_FOUND)

    override suspend fun liftRestriction(userId: Long): AppResult<ProcessingRestrictionStatus, PrivacyRightsError> =
        AppResult.Error(PrivacyRightsError.USER_NOT_FOUND)
}

private class FakeModerationService : ModerationService {
    override suspend fun submitReport(command: SubmitContentReportCommand): AppResult<ContentReport, ModerationError> =
        AppResult.Error(ModerationError.GOOD_FAITH_CONFIRMATION_REQUIRED)
}
