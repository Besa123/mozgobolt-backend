/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.moderation.routing

import com.mozgobolt.core.TEST_JWT_AUDIENCE
import com.mozgobolt.core.TEST_JWT_ISSUER
import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.data.validator.StandardEmailValidator
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.testTokenManager
import com.mozgobolt.feature.moderation.domain.ModerationRepository
import com.mozgobolt.feature.moderation.domain.model.ContentReport
import com.mozgobolt.feature.moderation.domain.model.ModerationTrack
import com.mozgobolt.feature.moderation.domain.model.NewContentReport
import com.mozgobolt.feature.moderation.routing.dto.response.ContentReportResponseDto
import com.mozgobolt.feature.moderation.service.ModerationServiceI
import com.mozgobolt.feature.user.routing.postJson
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.toKotlinDuration

private class RecordingModerationRepository : ModerationRepository {
    val reports = mutableListOf<ContentReport>()
    private var nextId = 100L

    override suspend fun create(report: NewContentReport): ContentReport {
        val saved =
            ContentReport(
                id = nextId++,
                track = report.track,
                targetType = report.targetType,
                targetId = report.targetId,
                reason = report.reason,
                exactLocation = report.exactLocation,
                reporterName = report.reporterName,
                reporterEmail = report.reporterEmail,
                isGoodFaithConfirmed = report.isGoodFaithConfirmed,
                isReporterIdentitySecret = report.isReporterIdentitySecret,
                submittedByUserId = report.submittedByUserId,
                submittedAt = report.submittedAt,
                slaDueAt = report.slaDueAt,
                status = report.status,
            )
        reports += saved
        return saved
    }

    override suspend fun findById(reportId: Long): ContentReport? = reports.find { it.id == reportId }

    override suspend fun anonymizeReportsSubmittedBy(userId: Long): Int {
        var updated = 0
        reports.replaceAll { report ->
            if (report.submittedByUserId == userId) {
                updated++
                report.copy(
                    submittedByUserId = null,
                    reporterName = null,
                    reporterEmail = null,
                )
            } else {
                report
            }
        }
        return updated
    }
}

class ModerationRoutesTest {
    private val fixedNow = Instant.parse("2026-12-26T10:00:00Z")

    private fun newService(repo: RecordingModerationRepository) =
        ModerationServiceI(
            moderationRepository = repo,
            emailValidator = StandardEmailValidator(),
            tx = NoopTransactionalRunner(),
            clock = Clock.fixed(fixedNow, ZoneOffset.UTC),
        )

    @Test
    fun `POST moderation reports creates report with 201, computes SLA, and never echoes reporterEmail`() =
        testApplication {
            configureTestEnvironment()
            val repo = RecordingModerationRepository()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        moderationRoutes(
                            moderationService = newService(repo),
                            idempotencyStore = FakeIdempotencyStore(),
                        )
                    }
                }
            }

            val response =
                postJson(
                    "/api/v1/moderation/reports",
                    """
                    {
                      "track": "EKERTV_13_IP",
                      "targetType": "VEHICLE_PICTURE",
                      "targetId": 55,
                      "reason": "Trademark infringement on vehicle wrap",
                      "exactLocation": "/api/v1/vehicles/55/picture",
                      "reporterName": "Rights Holder",
                      "reporterEmail": "rights@example.com",
                      "isGoodFaithConfirmed": true
                    }
                    """.trimIndent(),
                )

            assertEquals(HttpStatusCode.Created, response.status)
            val bodyText = response.bodyAsText()
            assertFalse(bodyText.contains("rights@example.com"))
            assertFalse(bodyText.contains("Rights Holder"))
            val dto = Json.decodeFromString<ContentReportResponseDto>(bodyText)
            assertEquals(100L, dto.id)
            assertEquals("EKERTV_13_IP", dto.track)
            assertEquals("OPEN", dto.status)
            assertEquals(fixedNow.toString(), dto.submittedAt)
            assertEquals(fixedNow.plusSeconds(12 * 3600).toString(), dto.slaDueAt)
            assertEquals("rights@example.com", repo.reports.single().reporterEmail)
        }

    @Test
    fun `POST moderation reports enforces good faith, NUL rejection, CSAM PII stripping, and minor secrecy`() =
        testApplication {
            configureTestEnvironment()
            val repo = RecordingModerationRepository()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        moderationRoutes(
                            moderationService = newService(repo),
                            idempotencyStore = FakeIdempotencyStore(),
                        )
                    }
                }
            }

            val notConfirmed =
                postJson(
                    "/api/v1/moderation/reports",
                    """
                    {
                      "targetType": "VEHICLE",
                      "targetId": 1,
                      "reason": "Unlawful content",
                      "exactLocation": "/api/v1/vehicles/1",
                      "isGoodFaithConfirmed": false
                    }
                    """.trimIndent(),
                )
            assertEquals(HttpStatusCode.BadRequest, notConfirmed.status)
            assertEquals("VALIDATION_FAILED", Json.decodeFromString<ProblemDetails>(notConfirmed.bodyAsText()).code)

            val nulByteReason =
                postJson(
                    "/api/v1/moderation/reports",
                    """
                    {
                      "targetType": "VEHICLE",
                      "targetId": 1,
                      "reason": "Bad\u0000reason",
                      "exactLocation": "/api/v1/vehicles/1",
                      "isGoodFaithConfirmed": true
                    }
                    """.trimIndent(),
                )
            assertEquals(HttpStatusCode.BadRequest, nulByteReason.status)
            assertEquals("VALIDATION_FAILED", Json.decodeFromString<ProblemDetails>(nulByteReason.bodyAsText()).code)

            val csamResponse =
                postJson(
                    "/api/v1/moderation/reports",
                    """
                    {
                      "targetType": "VEHICLE_PICTURE",
                      "targetId": 77,
                      "reason": "CSAM report",
                      "exactLocation": "/api/v1/vehicles/77/picture",
                      "reporterName": "Must Strip",
                      "reporterEmail": "strip@example.com",
                      "isGoodFaithConfirmed": true,
                      "isCsamReport": true
                    }
                    """.trimIndent(),
                )
            assertEquals(HttpStatusCode.Created, csamResponse.status)
            val csamStored = repo.reports.last()
            assertNull(csamStored.reporterName)
            assertNull(csamStored.reporterEmail)
            assertEquals(ModerationTrack.DSA_ART16, csamStored.track)

            val minorResponse =
                postJson(
                    "/api/v1/moderation/reports",
                    """
                    {
                      "track": "EKERTV_13_MINOR",
                      "targetType": "COMPANY",
                      "targetId": 88,
                      "reason": "Harmful to minors",
                      "exactLocation": "/api/v1/companies/88",
                      "isGoodFaithConfirmed": true
                    }
                    """.trimIndent(),
                )
            assertEquals(HttpStatusCode.Created, minorResponse.status)
            val minorStored = repo.reports.last()
            assertTrue(minorStored.isReporterIdentitySecret)
            assertEquals(fixedNow.plusSeconds(24 * 3600), minorStored.slaDueAt)
        }

    @Test
    fun `POST moderation reports deduplicates idempotent retries`() =
        testApplication {
            configureTestEnvironment()
            val repo = RecordingModerationRepository()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        moderationRoutes(
                            moderationService = newService(repo),
                            idempotencyStore = FakeIdempotencyStore(),
                        )
                    }
                }
            }
            val key = UUID.randomUUID().toString()
            val payload =
                """
                {
                  "targetType": "VEHICLE",
                  "targetId": 12,
                  "reason": "Illegal advertisement",
                  "exactLocation": "/api/v1/vehicles/12",
                  "isGoodFaithConfirmed": true
                }
                """.trimIndent()

            val first = postJson("/api/v1/moderation/reports", payload) { header("Idempotency-Key", key) }
            val second = postJson("/api/v1/moderation/reports", payload) { header("Idempotency-Key", key) }

            assertEquals(HttpStatusCode.Created, first.status)
            assertEquals(HttpStatusCode.Created, second.status)
            assertEquals("true", second.headers["X-Idempotency-Replayed"])
            assertEquals(1, repo.reports.size)
        }

    @Test
    fun `POST moderation reports captures submittedByUserId for valid JWT and strips it for CSAM`() =
        testApplication {
            configureTestEnvironment()
            val repo = RecordingModerationRepository()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        moderationRoutes(
                            moderationService = newService(repo),
                            idempotencyStore = FakeIdempotencyStore(),
                        )
                    }
                }
            }
            val validToken = testAccessTokenFor(userId = 42L, role = "BUYER")

            val regularResponse =
                postJson(
                    "/api/v1/moderation/reports",
                    """
                    {
                      "targetType": "VEHICLE",
                      "targetId": 19,
                      "reason": "Illegal parking",
                      "exactLocation": "/api/v1/vehicles/19",
                      "isGoodFaithConfirmed": true
                    }
                    """.trimIndent(),
                ) { bearerAuth(validToken) }

            assertEquals(HttpStatusCode.Created, regularResponse.status)
            assertEquals(42L, repo.reports.last().submittedByUserId)

            val csamResponse =
                postJson(
                    "/api/v1/moderation/reports",
                    """
                    {
                      "targetType": "VEHICLE_PICTURE",
                      "targetId": 20,
                      "reason": "CSAM report",
                      "exactLocation": "/api/v1/vehicles/20/picture",
                      "reporterName": "Should Strip",
                      "reporterEmail": "strip@example.com",
                      "isGoodFaithConfirmed": true,
                      "isCsamReport": true
                    }
                    """.trimIndent(),
                ) { bearerAuth(validToken) }

            assertEquals(HttpStatusCode.Created, csamResponse.status)
            val csamStored = repo.reports.last()
            assertNull(csamStored.submittedByUserId)
            assertNull(csamStored.reporterName)
            assertNull(csamStored.reporterEmail)
        }

    @Test
    fun `POST moderation reports degrades missing, expired, invalid, and revoked JWTs anonymously without 401`() =
        testApplication {
            configureTestEnvironment()
            val repo = RecordingModerationRepository()
            val revokedFamilyId = UUID.randomUUID().toString()
            val sessionValidator =
                AccessTokenSessionValidator { _, familyId, expiresAt ->
                    if (familyId == revokedFamilyId) {
                        null
                    } else {
                        Duration.between(Instant.now(), expiresAt).toKotlinDuration()
                    }
                }
            application {
                installTestModules(accessTokenSessionValidator = sessionValidator)
                routing {
                    apiV1 {
                        moderationRoutes(
                            moderationService = newService(repo),
                            idempotencyStore = FakeIdempotencyStore(),
                        )
                    }
                }
            }

            val payload =
                """
                {
                  "targetType": "VEHICLE",
                  "targetId": 31,
                  "reason": "Misleading storefront",
                  "exactLocation": "/api/v1/vehicles/31",
                  "isGoodFaithConfirmed": true
                }
                """.trimIndent()

            val missingAuth = postJson("/api/v1/moderation/reports", payload)
            assertEquals(HttpStatusCode.Created, missingAuth.status)
            assertNull(repo.reports.last().submittedByUserId)

            val expiredToken =
                testTokenManager().generateAccessToken(
                    userId = 42L,
                    role = "BUYER",
                    familyId = UUID.randomUUID().toString(),
                    issuedAt = Instant.now().minusSeconds(7_200),
                )
            val expiredAuth = postJson("/api/v1/moderation/reports", payload) { bearerAuth(expiredToken) }
            assertEquals(HttpStatusCode.Created, expiredAuth.status)
            assertNull(expiredAuth.headers[HttpHeaders.WWWAuthenticate])
            assertNull(repo.reports.last().submittedByUserId)

            val wrongKeyToken =
                JwtTokenManager(
                    secret = UUID.randomUUID().toString(),
                    audience = TEST_JWT_AUDIENCE,
                    issuer = TEST_JWT_ISSUER,
                ).generateAccessToken(
                    userId = 42L,
                    role = "BUYER",
                    familyId = UUID.randomUUID().toString(),
                    issuedAt = Instant.now(),
                )
            val invalidAuth = postJson("/api/v1/moderation/reports", payload) { bearerAuth(wrongKeyToken) }
            assertEquals(HttpStatusCode.Created, invalidAuth.status)
            assertNull(invalidAuth.headers[HttpHeaders.WWWAuthenticate])
            assertNull(repo.reports.last().submittedByUserId)

            val revokedToken = testAccessTokenFor(userId = 42L, role = "BUYER", familyId = revokedFamilyId)
            val revokedAuth = postJson("/api/v1/moderation/reports", payload) { bearerAuth(revokedToken) }
            assertEquals(HttpStatusCode.Created, revokedAuth.status)
            assertNull(revokedAuth.headers[HttpHeaders.WWWAuthenticate])
            assertNull(repo.reports.last().submittedByUserId)
        }

    @Test
    fun `POST moderation reports enforces AUTH_LIMIT 429 rate limit`() =
        testApplication {
            configureTestEnvironment()
            val repo = RecordingModerationRepository()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        moderationRoutes(
                            moderationService = newService(repo),
                            idempotencyStore = FakeIdempotencyStore(),
                        )
                    }
                }
            }
            val payload =
                """
                {
                  "targetType": "VEHICLE",
                  "targetId": 45,
                  "reason": "Unlawful offer",
                  "exactLocation": "/api/v1/vehicles/45",
                  "isGoodFaithConfirmed": true
                }
                """.trimIndent()

            val responses = (1..6).map { postJson("/api/v1/moderation/reports", payload) }

            assertEquals(List(5) { HttpStatusCode.Created }, responses.take(5).map { it.status })
            assertEquals(HttpStatusCode.TooManyRequests, responses.last().status)
            assertEquals(5, repo.reports.size)
        }
}
