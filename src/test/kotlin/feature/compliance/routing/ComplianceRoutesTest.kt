/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.feature.compliance.domain.ComplianceService
import com.mozgobolt.feature.compliance.domain.model.AcknowledgeTrackingNoticeCommand
import com.mozgobolt.feature.compliance.domain.model.ComplianceError
import com.mozgobolt.feature.compliance.domain.model.ConsentAction
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import com.mozgobolt.feature.compliance.domain.model.ConsentRecord
import com.mozgobolt.feature.compliance.domain.model.CurrentConsentState
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentType
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentVersion
import com.mozgobolt.feature.compliance.domain.model.RecordConsentCommand
import com.mozgobolt.feature.compliance.domain.model.TrackingNoticeStatus
import com.mozgobolt.feature.compliance.domain.model.UserPolicyAcknowledgement
import com.mozgobolt.feature.compliance.routing.dto.response.ConsentRecordResponseDto
import com.mozgobolt.feature.compliance.routing.dto.response.CurrentConsentStateResponseDto
import com.mozgobolt.feature.compliance.routing.dto.response.ImpresszumResponseDto
import com.mozgobolt.feature.compliance.routing.dto.response.LegalDocumentVersionResponseDto
import com.mozgobolt.feature.compliance.routing.dto.response.MachineReadableTermsResponseDto
import com.mozgobolt.feature.compliance.routing.dto.response.TrackingNoticeStatusResponseDto
import com.mozgobolt.feature.compliance.routing.dto.response.UserPolicyAcknowledgementResponseDto
import com.mozgobolt.feature.user.routing.postJson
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
import kotlin.test.assertTrue

class ComplianceRoutesTest {
    private class FakeComplianceService : ComplianceService {
        var documentsResult: List<LegalDocumentVersion> = emptyList()
        var lastDocumentsLanguageArg: String? = "UNSET"
        var userConsentsResult: List<CurrentConsentState> = emptyList()
        var recordConsentCallCount = 0
            private set
        var recordConsentResult: AppResult<ConsentRecord, ComplianceError> =
            AppResult.Success(
                ConsentRecord(
                    id = 100L,
                    userId = 1L,
                    purpose = ConsentPurpose.PROXIMITY_ALERTS,
                    action = ConsentAction.GRANTED,
                    legalDocumentVersionId = 5L,
                    uiSurface = "settings",
                    method = "toggle",
                    occurredAt = Instant.parse("2026-12-25T10:00:00Z"),
                    expiresAt = null,
                ),
            )
        var withdrawConsentResult: AppResult<ConsentRecord, ComplianceError> =
            AppResult.Success(
                ConsentRecord(
                    id = 101L,
                    userId = 1L,
                    purpose = ConsentPurpose.PROXIMITY_ALERTS,
                    action = ConsentAction.WITHDRAWN,
                    legalDocumentVersionId = 5L,
                    uiSurface = "settings",
                    method = "explicit_withdrawal",
                    occurredAt = Instant.parse("2026-12-25T10:05:00Z"),
                    expiresAt = null,
                ),
            )
        var lastWithdrawUiSurface: String? = null
        var trackingNoticeStatusResult: AppResult<TrackingNoticeStatus, ComplianceError> =
            AppResult.Success(
                TrackingNoticeStatus(
                    companyId = 5L,
                    documentVersion = null,
                    acknowledged = true,
                    acknowledgedAt = null,
                ),
            )
        var acknowledgeResult: AppResult<UserPolicyAcknowledgement, ComplianceError> =
            AppResult.Success(
                UserPolicyAcknowledgement(
                    id = 11L,
                    userId = 1L,
                    companyId = 5L,
                    actorCapacity = "EMPLOYEE",
                    legalDocumentVersionId = 20L,
                    noticeSha256 = "d".repeat(64),
                    acknowledgedAt = Instant.parse("2026-12-25T10:00:00Z"),
                ),
            )
        var acknowledgeCallCount = 0
            private set

        override suspend fun listCurrentDocuments(language: String?): List<LegalDocumentVersion> {
            lastDocumentsLanguageArg = language
            return documentsResult
        }

        override suspend fun listUserConsents(userId: Long): List<CurrentConsentState> = userConsentsResult

        override suspend fun recordConsent(command: RecordConsentCommand): AppResult<ConsentRecord, ComplianceError> {
            recordConsentCallCount++
            return recordConsentResult
        }

        override suspend fun withdrawConsent(
            userId: Long,
            purpose: ConsentPurpose,
            uiSurface: String,
        ): AppResult<ConsentRecord, ComplianceError> {
            lastWithdrawUiSurface = uiSurface
            return withdrawConsentResult
        }

        override suspend fun getTrackingNoticeStatus(
            userId: Long,
            companyId: Long,
            language: String?,
        ): AppResult<TrackingNoticeStatus, ComplianceError> = trackingNoticeStatusResult

        override suspend fun acknowledgeTrackingNotice(
            command: AcknowledgeTrackingNoticeCommand,
        ): AppResult<UserPolicyAcknowledgement, ComplianceError> {
            acknowledgeCallCount++
            return acknowledgeResult
        }
    }

    private fun ApplicationTestBuilder.installComplianceApp(
        service: FakeComplianceService,
        legalConfig: AppConfig.Legal = sampleLegalConfig(),
        isUserEmailVerified: suspend (Long) -> Boolean = { true },
    ) {
        configureTestEnvironment()
        application {
            installTestModules()
        }
        routing {
            apiV1 {
                complianceRoutes(
                    complianceService = service,
                    legalConfig = legalConfig,
                    idempotencyStore = FakeIdempotencyStore(),
                    isUserEmailVerified = isUserEmailVerified,
                )
            }
        }
    }

    @Test
    fun `public legal impresszum and machine-readable terms return configured Ekertv and DSA metadata`() =
        testApplication {
            val service =
                FakeComplianceService().apply {
                    documentsResult =
                        listOf(
                            LegalDocumentVersion(
                                id = 5L,
                                docType = LegalDocumentType.TERMS_AND_CONDITIONS,
                                language = "hu",
                                version = "2026.1",
                                contentSha256 = "b".repeat(64),
                                contentText = "ÁSZF szöveg",
                                effectiveAt = Instant.parse("2026-12-01T00:00:00Z"),
                            ),
                        )
                }
            installComplianceApp(service)

            val impresszumResponse = client.get("/api/v1/legal/impresszum")
            assertEquals(HttpStatusCode.OK, impresszumResponse.status)
            val impresszum = Json.decodeFromString<ImpresszumResponseDto>(impresszumResponse.bodyAsText())
            assertEquals("MozgoKofa Kft.", impresszum.providerName)
            assertEquals(listOf("hu", "en"), impresszum.dsaAcceptedLanguages)
            assertTrue(impresszum.isNonAutomatedUserContact)

            val termsResponse = client.get("/api/v1/legal/terms")
            assertEquals(HttpStatusCode.OK, termsResponse.status)
            val terms = Json.decodeFromString<MachineReadableTermsResponseDto>(termsResponse.bodyAsText())
            assertEquals("MozgoKofa Kft.", terms.serviceName)
            assertTrue(terms.humanReview.isHumanReviewAvailable)
            assertFalse(terms.algorithmicTransparency.hasAlgorithmicAdProfiling)
            assertEquals(3, terms.internalComplaintHandling.retentionYears)
            assertEquals(1, terms.currentDocuments.size)
            assertEquals("2026.1", terms.currentDocuments.single().version)
        }

    @Test
    fun `public current legal documents endpoint normalizes language and rejects invalid tags`() =
        testApplication {
            val service =
                FakeComplianceService().apply {
                    documentsResult =
                        listOf(
                            LegalDocumentVersion(
                                id = 9L,
                                docType = LegalDocumentType.PRIVACY_NOTICE,
                                language = "hu",
                                version = "1.0",
                                contentSha256 = "c".repeat(64),
                                contentText = "Adatkezelési tájékoztató",
                                effectiveAt = Instant.parse("2026-12-01T00:00:00Z"),
                            ),
                        )
                }
            installComplianceApp(service)

            val okResponse = client.get("/api/v1/legal/documents/current?language=HU")
            assertEquals(HttpStatusCode.OK, okResponse.status)
            assertEquals("hu", service.lastDocumentsLanguageArg)
            val docs = Json.decodeFromString<List<LegalDocumentVersionResponseDto>>(okResponse.bodyAsText())
            assertEquals(9L, docs.single().id)

            val badBlank = client.get("/api/v1/legal/documents/current?language=")
            assertEquals(HttpStatusCode.BadRequest, badBlank.status)
            assertEquals("INVALID_LANGUAGE", Json.decodeFromString<ProblemDetails>(badBlank.bodyAsText()).code)

            val badChars = client.get("/api/v1/legal/documents/current?language=hu%20DROP")
            assertEquals(HttpStatusCode.BadRequest, badChars.status)
            assertEquals("INVALID_LANGUAGE", Json.decodeFromString<ProblemDetails>(badChars.bodyAsText()).code)
        }

    @Test
    fun `consents endpoints require authentication and allow unverified users to view, grant, and withdraw`() =
        testApplication {
            val service =
                FakeComplianceService().apply {
                    userConsentsResult =
                        listOf(
                            CurrentConsentState(
                                purpose = ConsentPurpose.PROXIMITY_ALERTS,
                                granted = true,
                                legalDocumentVersionId = 5L,
                                updatedAt = Instant.parse("2026-12-25T10:00:00Z"),
                                expiresAt = null,
                            ),
                        )
                }
            installComplianceApp(service)

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/consents").status)
            assertEquals(
                HttpStatusCode.Unauthorized,
                postJson(
                    "/api/v1/consents",
                    """{"purpose":"PROXIMITY_ALERTS","legalDocumentVersionId":5,"uiSurface":"settings",""" +
                        """"method":"toggle"}""",
                ).status,
            )
            assertEquals(HttpStatusCode.Unauthorized, client.delete("/api/v1/consents/PROXIMITY_ALERTS").status)

            val buyerToken = testAccessTokenFor(userId = 1L, role = "BUYER")
            val listResponse = client.get("/api/v1/consents") { bearerAuth(buyerToken) }
            assertEquals(HttpStatusCode.OK, listResponse.status)
            val listed = Json.decodeFromString<List<CurrentConsentStateResponseDto>>(listResponse.bodyAsText())
            assertEquals(1, listed.size)
            assertTrue(listed.single().granted)

            val body =
                """{"purpose":"PROXIMITY_ALERTS","legalDocumentVersionId":5,"uiSurface":"settings",""" +
                    """"method":"toggle"}"""
            val createFirst =
                postJson("/api/v1/consents", body) {
                    bearerAuth(buyerToken)
                    header("Idempotency-Key", "consent-grant-1")
                }
            val createReplay =
                postJson("/api/v1/consents", body) {
                    bearerAuth(buyerToken)
                    header("Idempotency-Key", "consent-grant-1")
                }
            assertEquals(HttpStatusCode.Created, createFirst.status)
            assertEquals(HttpStatusCode.Created, createReplay.status)
            assertEquals("true", createReplay.headers["X-Idempotency-Replayed"])
            assertEquals(1, service.recordConsentCallCount)
            val createdDto = Json.decodeFromString<ConsentRecordResponseDto>(createFirst.bodyAsText())
            assertEquals("GRANTED", createdDto.action)

            val withdrawResponse =
                client.delete("/api/v1/consents/PROXIMITY_ALERTS") {
                    bearerAuth(buyerToken)
                    header("X-Ui-Surface", "privacy_center")
                }
            assertEquals(HttpStatusCode.OK, withdrawResponse.status)
            assertEquals("privacy_center", service.lastWithdrawUiSurface)
            val withdrawnDto = Json.decodeFromString<ConsentRecordResponseDto>(withdrawResponse.bodyAsText())
            assertEquals("WITHDRAWN", withdrawnDto.action)
        }

    @Test
    fun `consents endpoints map invalid request payloads and missing document or prior consent cleanly`() =
        testApplication {
            val service =
                FakeComplianceService().apply {
                    recordConsentResult = AppResult.Error(ComplianceError.DOCUMENT_VERSION_NOT_FOUND)
                    withdrawConsentResult = AppResult.Error(ComplianceError.DOCUMENT_VERSION_NOT_FOUND)
                }
            installComplianceApp(service)
            val token = testAccessTokenFor(userId = 2L, role = "VENDOR")

            val invalidDto =
                postJson(
                    "/api/v1/consents",
                    """{"purpose":"UNKNOWN","legalDocumentVersionId":0,"uiSurface":"","method":"toggle",""" +
                        """"expiresAt":"not-a-timestamp"}""",
                ) {
                    bearerAuth(token)
                }
            assertEquals(HttpStatusCode.BadRequest, invalidDto.status)
            assertEquals("VALIDATION_FAILED", Json.decodeFromString<ProblemDetails>(invalidDto.bodyAsText()).code)
            assertEquals(0, service.recordConsentCallCount)

            val missingDoc =
                postJson(
                    "/api/v1/consents",
                    """{"purpose":"PROXIMITY_ALERTS","legalDocumentVersionId":99,"uiSurface":"settings",""" +
                        """"method":"toggle"}""",
                ) {
                    bearerAuth(token)
                }
            assertEquals(HttpStatusCode.NotFound, missingDoc.status)
            assertEquals(
                "DOCUMENT_VERSION_NOT_FOUND",
                Json.decodeFromString<ProblemDetails>(missingDoc.bodyAsText()).code,
            )

            val invalidPurposeDelete =
                client.delete("/api/v1/consents/NOT_A_PURPOSE") { bearerAuth(token) }
            assertEquals(HttpStatusCode.BadRequest, invalidPurposeDelete.status)
            assertEquals(
                "INVALID_PURPOSE",
                Json.decodeFromString<ProblemDetails>(invalidPurposeDelete.bodyAsText()).code,
            )

            val neverGrantedDelete =
                client.delete("/api/v1/consents/OPTIONAL_ANALYTICS") { bearerAuth(token) }
            assertEquals(HttpStatusCode.NotFound, neverGrantedDelete.status)
            assertEquals(
                "DOCUMENT_VERSION_NOT_FOUND",
                Json.decodeFromString<ProblemDetails>(neverGrantedDelete.bodyAsText()).code,
            )
        }

    @Test
    fun `tracking notice routes require verified email, validate payloads, and replay idempotently`() =
        testApplication {
            val service =
                FakeComplianceService().apply {
                    trackingNoticeStatusResult =
                        AppResult.Success(
                            TrackingNoticeStatus(
                                companyId = 5L,
                                documentVersion =
                                    LegalDocumentVersion(
                                        id = 20L,
                                        docType = LegalDocumentType.WORKPLACE_TRACKING_NOTICE,
                                        language = "hu",
                                        version = "1.0",
                                        contentSha256 = "d".repeat(64),
                                        contentText = "GPS tájékoztató",
                                        effectiveAt = Instant.parse("2026-12-01T00:00:00Z"),
                                    ),
                                acknowledged = false,
                                acknowledgedAt = null,
                            ),
                        )
                }
            installComplianceApp(service)
            val token = testAccessTokenFor(userId = 1L, role = "VENDOR")

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/companies/5/tracking-notice").status)

            val statusResponse = client.get("/api/v1/companies/5/tracking-notice") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, statusResponse.status)
            val statusDto = Json.decodeFromString<TrackingNoticeStatusResponseDto>(statusResponse.bodyAsText())
            assertEquals(20L, statusDto.documentVersion?.id)
            assertFalse(statusDto.acknowledged)

            val invalidBody =
                postJson(
                    "/api/v1/companies/5/tracking-notice/acknowledge",
                    """{"legalDocumentVersionId":0,"actorCapacity":"UNKNOWN"}""",
                ) { bearerAuth(token) }
            assertEquals(HttpStatusCode.BadRequest, invalidBody.status)
            assertEquals(0, service.acknowledgeCallCount)

            val ackBody = """{"legalDocumentVersionId":20,"actorCapacity":"EMPLOYEE"}"""
            val firstAck =
                postJson("/api/v1/companies/5/tracking-notice/acknowledge", ackBody) {
                    bearerAuth(token)
                    header("Idempotency-Key", "ack-notice-1")
                }
            val replayAck =
                postJson("/api/v1/companies/5/tracking-notice/acknowledge", ackBody) {
                    bearerAuth(token)
                    header("Idempotency-Key", "ack-notice-1")
                }
            assertEquals(HttpStatusCode.OK, firstAck.status)
            assertEquals(HttpStatusCode.OK, replayAck.status)
            assertEquals("true", replayAck.headers["X-Idempotency-Replayed"])
            assertEquals(1, service.acknowledgeCallCount)
            val ackDto = Json.decodeFromString<UserPolicyAcknowledgementResponseDto>(firstAck.bodyAsText())
            assertEquals("EMPLOYEE", ackDto.actorCapacity)

            service.trackingNoticeStatusResult = AppResult.Error(ComplianceError.NOT_A_MEMBER)
            val forbidden = client.get("/api/v1/companies/5/tracking-notice") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Forbidden, forbidden.status)
        }

    @Test
    fun `unverified account receives 403 EMAIL_NOT_VERIFIED on tracking notice routes`() =
        testApplication {
            val service = FakeComplianceService()
            installComplianceApp(service, isUserEmailVerified = { false })
            val token = testAccessTokenFor(userId = 1L, role = "VENDOR")

            val getResponse = client.get("/api/v1/companies/5/tracking-notice") { bearerAuth(token) }
            val postResponse =
                postJson(
                    "/api/v1/companies/5/tracking-notice/acknowledge",
                    """{"legalDocumentVersionId":20,"actorCapacity":"EMPLOYEE"}""",
                ) { bearerAuth(token) }

            assertEquals(HttpStatusCode.Forbidden, getResponse.status)
            assertEquals(HttpStatusCode.Forbidden, postResponse.status)
            assertEquals("EMAIL_NOT_VERIFIED", Json.decodeFromString<ProblemDetails>(getResponse.bodyAsText()).code)
        }

    private fun sampleLegalConfig() =
        AppConfig.Legal(
            providerName = "MozgoKofa Kft.",
            seatAddress = "1051 Budapest, Test utca 1.",
            contactEmail = "legal@example.invalid",
            registrationCourt = "Fővárosi Törvényszék Cégbírósága",
            registrationNumber = "01-09-000000",
            taxNumber = "12345678-2-41",
            hostingProviderName = "EEA Cloud Host",
            hostingProviderAddress = "Frankfurt am Main, Germany",
            hostingProviderEmail = "abuse@host.example.invalid",
            dsaAuthorityContactEmail = "dsa-authority@example.invalid",
            dsaUserContactEmail = "dsa-support@example.invalid",
            dsaUserContactUrl = "https://example.invalid/dsa-contact",
            dsaAcceptedLanguages = "hu,en",
        )
}
