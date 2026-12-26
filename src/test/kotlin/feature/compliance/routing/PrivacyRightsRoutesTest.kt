/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.compliance.domain.PrivacyRightsService
import com.mozgobolt.feature.compliance.domain.model.ConsentAction
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import com.mozgobolt.feature.compliance.domain.model.ConsentRecord
import com.mozgobolt.feature.compliance.domain.model.ExportMetadata
import com.mozgobolt.feature.compliance.domain.model.ExportRetentionWindows
import com.mozgobolt.feature.compliance.domain.model.ExportedCompanyFavorite
import com.mozgobolt.feature.compliance.domain.model.ExportedCompanyMembership
import com.mozgobolt.feature.compliance.domain.model.ExportedDeviceInstallation
import com.mozgobolt.feature.compliance.domain.model.ExportedSavedLocation
import com.mozgobolt.feature.compliance.domain.model.ExportedUserProfile
import com.mozgobolt.feature.compliance.domain.model.ExportedVehicleAssignment
import com.mozgobolt.feature.compliance.domain.model.ExportedVehiclePing
import com.mozgobolt.feature.compliance.domain.model.PersonalDataExport
import com.mozgobolt.feature.compliance.domain.model.PrivacyExportScope
import com.mozgobolt.feature.compliance.domain.model.PrivacyRightsError
import com.mozgobolt.feature.compliance.domain.model.UserPolicyAcknowledgement
import com.mozgobolt.feature.compliance.routing.dto.response.PersonalDataExportResponseDto
import com.mozgobolt.feature.compliance.routing.dto.response.ProcessingRestrictionResponseDto
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionStatus
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.routing.postJson
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PrivacyRightsRoutesTest {
    private class FakePrivacyRightsService : PrivacyRightsService {
        var lastRequestedScope: PrivacyExportScope? = null
        var requestRestrictionCallCount = 0
            private set
        var liftRestrictionCallCount = 0
            private set
        var exportResult: AppResult<PersonalDataExport, PrivacyRightsError>? = null
        var requestRestrictionResult: AppResult<ProcessingRestrictionStatus, PrivacyRightsError> =
            AppResult.Success(
                ProcessingRestrictionStatus(
                    state = ProcessingRestrictionState.RESTRICTED_ACCURACY,
                    reason = "Accuracy check",
                    restrictedAt = Instant.parse("2026-12-26T09:00:00Z"),
                ),
            )
        var liftRestrictionResult: AppResult<ProcessingRestrictionStatus, PrivacyRightsError> =
            AppResult.Success(
                ProcessingRestrictionStatus(
                    state = ProcessingRestrictionState.NONE,
                    reason = null,
                    restrictedAt = null,
                ),
            )

        override suspend fun exportPersonalData(
            userId: Long,
            scope: PrivacyExportScope,
        ): AppResult<PersonalDataExport, PrivacyRightsError> {
            lastRequestedScope = scope
            return exportResult ?: AppResult.Success(sampleExport(userId, scope))
        }

        override suspend fun requestRestriction(
            userId: Long,
            state: ProcessingRestrictionState,
            reason: String?,
        ): AppResult<ProcessingRestrictionStatus, PrivacyRightsError> {
            requestRestrictionCallCount++
            return requestRestrictionResult
        }

        override suspend fun liftRestriction(
            userId: Long,
        ): AppResult<ProcessingRestrictionStatus, PrivacyRightsError> {
            liftRestrictionCallCount++
            return liftRestrictionResult
        }
    }

    private fun ApplicationTestBuilder.installPrivacyRoutesApp(service: FakePrivacyRightsService) {
        configureTestEnvironment()
        application {
            installTestModules()
        }
        routing {
            apiV1 {
                privacyRightsRoutes(
                    privacyRightsService = service,
                    idempotencyStore = FakeIdempotencyStore(),
                )
            }
        }
    }

    @Test
    fun `privacy export and restriction endpoints require authentication`() =
        testApplication {
            installPrivacyRoutesApp(FakePrivacyRightsService())

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/privacy/export").status)
            assertEquals(
                HttpStatusCode.Unauthorized,
                postJson(
                    "/api/v1/privacy/restriction",
                    """{"state":"RESTRICTED_ACCURACY","reason":"Check"}""",
                ).status,
            )
            assertEquals(HttpStatusCode.Unauthorized, client.delete("/api/v1/privacy/restriction").status)
        }

    @Test
    fun `GET privacy export supports access default, portability scope, and rejects invalid scope`() =
        testApplication {
            val service = FakePrivacyRightsService()
            installPrivacyRoutesApp(service)
            val buyerToken = testAccessTokenFor(userId = 15L, role = "BUYER")

            val defaultExport = client.get("/api/v1/privacy/export") { bearerAuth(buyerToken) }
            assertEquals(HttpStatusCode.OK, defaultExport.status)
            assertEquals(PrivacyExportScope.ACCESS, service.lastRequestedScope)
            val accessText = defaultExport.bodyAsText()
            assertFalse("passwordHash" in accessText)
            assertFalse("installationIdHash" in accessText)
            val accessDto = Json.decodeFromString<PersonalDataExportResponseDto>(accessText)
            assertEquals("ACCESS", accessDto.scope)
            assertNotNull(accessDto.metadata)
            assertNotNull(accessDto.companyMemberships)
            assertNotNull(accessDto.policyAcknowledgements)
            assertEquals(1, accessDto.deviceInstallations?.size)
            assertEquals("ANDROID", accessDto.deviceInstallations?.single()?.platform)
            assertEquals(1, accessDto.vehiclePings?.size)
            assertEquals(3L, accessDto.vehiclePings?.single()?.vehicleId)

            val portabilityExport =
                client.get("/api/v1/privacy/export?scope=portability") { bearerAuth(buyerToken) }
            assertEquals(HttpStatusCode.OK, portabilityExport.status)
            assertEquals(PrivacyExportScope.PORTABILITY, service.lastRequestedScope)
            val portabilityDto =
                Json.decodeFromString<PersonalDataExportResponseDto>(portabilityExport.bodyAsText())
            assertEquals("PORTABILITY", portabilityDto.scope)
            assertNull(portabilityDto.metadata)
            assertNull(portabilityDto.companyMemberships)
            assertNull(portabilityDto.policyAcknowledgements)
            assertNull(portabilityDto.deviceInstallations)
            assertNull(portabilityDto.vehiclePings)

            val invalidScope = client.get("/api/v1/privacy/export?scope=everything") { bearerAuth(buyerToken) }
            assertEquals(HttpStatusCode.BadRequest, invalidScope.status)
            assertEquals(
                "INVALID_EXPORT_SCOPE",
                Json.decodeFromString<ProblemDetails>(invalidScope.bodyAsText()).code,
            )
        }

    @Test
    fun `POST and DELETE privacy restriction validate payload, replay idempotently, and lift back to NONE`() =
        testApplication {
            val service = FakePrivacyRightsService()
            installPrivacyRoutesApp(service)
            val vendorToken = testAccessTokenFor(userId = 15L, role = "VENDOR")

            val rejectedNone =
                postJson(
                    "/api/v1/privacy/restriction",
                    """{"state":"NONE","reason":"Should fail"}""",
                ) { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.BadRequest, rejectedNone.status)
            assertEquals(
                "VALIDATION_FAILED",
                Json.decodeFromString<ProblemDetails>(rejectedNone.bodyAsText()).code,
            )
            assertEquals(0, service.requestRestrictionCallCount)

            val body = """{"state":"RESTRICTED_ACCURACY","reason":"Accuracy check"}"""
            val first =
                postJson("/api/v1/privacy/restriction", body) {
                    bearerAuth(vendorToken)
                    header("Idempotency-Key", "restrict-1")
                }
            val replay =
                postJson("/api/v1/privacy/restriction", body) {
                    bearerAuth(vendorToken)
                    header("Idempotency-Key", "restrict-1")
                }
            assertEquals(HttpStatusCode.OK, first.status)
            assertEquals(HttpStatusCode.OK, replay.status)
            assertEquals("true", replay.headers["X-Idempotency-Replayed"])
            assertEquals(1, service.requestRestrictionCallCount)
            val restrictedDto = Json.decodeFromString<ProcessingRestrictionResponseDto>(first.bodyAsText())
            assertEquals("RESTRICTED_ACCURACY", restrictedDto.state)
            assertEquals("Accuracy check", restrictedDto.reason)
            assertNotNull(restrictedDto.restrictedAt)

            val liftResponse = client.delete("/api/v1/privacy/restriction") { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.OK, liftResponse.status)
            assertEquals(1, service.liftRestrictionCallCount)
            val liftedDto = Json.decodeFromString<ProcessingRestrictionResponseDto>(liftResponse.bodyAsText())
            assertEquals("NONE", liftedDto.state)
            assertNull(liftedDto.reason)
            assertNull(liftedDto.restrictedAt)
        }
}

private fun sampleExport(
    userId: Long,
    scope: PrivacyExportScope,
): PersonalDataExport {
    val now = Instant.parse("2026-12-26T09:00:00Z")
    val metadata =
        if (scope == PrivacyExportScope.ACCESS) {
            ExportMetadata(
                exportedAt = now,
                legalBasisSummary = listOf("GDPR Art. 6(1)(b)"),
                retentionWindows =
                    ExportRetentionWindows(
                        syncEventsRetentionDays = 30,
                        proximityNotificationsRetentionDays = 30,
                        securityAuditLogRetentionDays = 365,
                        vehicleLocationsRetentionHours = 72,
                        vehicleAccessAuditLogRetentionDays = 180,
                        deviceInstallationIdleDays = 90,
                    ),
                configuredProcessors = listOf("PostgreSQL"),
                rightsSummary = listOf("GDPR Art. 15"),
                supervisoryAuthority = "NAIH (Nemzeti Adatvédelmi és Információszabadság Hatóság)",
                enumLegend = mapOf("UserRole" to mapOf("BUYER" to "Buyer")),
            )
        } else {
            null
        }
    return PersonalDataExport(
        scope = scope,
        exportedAt = now,
        profile =
            ExportedUserProfile(
                id = userId,
                email = "user$userId@example.com",
                name = "User $userId",
                role = UserRole.BUYER,
                emailVerified = false,
                phoneNumber = null,
                phoneNumberVisible = false,
                whatsappNumber = null,
                whatsappVisible = false,
                viberNumber = null,
                viberVisible = false,
                messengerUsername = null,
                messengerVisible = false,
                processingRestrictionState = ProcessingRestrictionState.NONE,
                restrictedAt = null,
                restrictionReason = null,
            ),
        companyMemberships =
            if (scope == PrivacyExportScope.ACCESS) {
                listOf(ExportedCompanyMembership(companyId = 1L, role = CompanyRole.MEMBER, joinedAt = now))
            } else {
                null
            },
        savedLocations =
            listOf(
                ExportedSavedLocation(
                    id = 1L,
                    label = "Home",
                    latitude = 47.5,
                    longitude = 19.0,
                    radiusKm = 1.5,
                    createdAt = now,
                ),
            ),
        companyFavorites = listOf(ExportedCompanyFavorite(companyId = 1L, createdAt = now)),
        vehicleAssignments =
            listOf(
                ExportedVehicleAssignment(
                    id = 2L,
                    vehicleId = 3L,
                    companyId = 1L,
                    startedAt = now,
                    endedAt = null,
                    shiftDurationSeconds = null,
                    sharesLocationWithCustomers = true,
                    actorCapacity = DriverActorCapacity.EMPLOYEE,
                ),
            ),
        consents =
            listOf(
                ConsentRecord(
                    id = 4L,
                    userId = userId,
                    purpose = ConsentPurpose.PROXIMITY_ALERTS,
                    action = ConsentAction.GRANTED,
                    legalDocumentVersionId = 1L,
                    uiSurface = "settings",
                    method = "toggle",
                    occurredAt = now,
                    expiresAt = null,
                ),
            ),
        policyAcknowledgements =
            if (scope == PrivacyExportScope.ACCESS) {
                listOf(
                    UserPolicyAcknowledgement(
                        id = 5L,
                        userId = userId,
                        companyId = 1L,
                        actorCapacity = "EMPLOYEE",
                        legalDocumentVersionId = 2L,
                        noticeSha256 = "a".repeat(64),
                        acknowledgedAt = now,
                    ),
                )
            } else {
                null
            },
        deviceInstallations =
            if (scope == PrivacyExportScope.ACCESS) {
                listOf(
                    ExportedDeviceInstallation(
                        id = 6L,
                        installationId = "install-sample-$userId",
                        platform = DevicePlatform.ANDROID,
                        createdAt = now,
                        updatedAt = now,
                        registrationVersion = 1L,
                    ),
                )
            } else {
                null
            },
        vehiclePings =
            if (scope == PrivacyExportScope.ACCESS) {
                listOf(ExportedVehiclePing(vehicleId = 3L, sentAt = now))
            } else {
                null
            },
        metadata = metadata,
    )
}
