/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.data.security.DpopProofVerifier
import com.mozgobolt.core.data.security.InMemoryDpopReplayCache
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.feature.user.domain.UserSessionService
import com.mozgobolt.feature.user.domain.model.AccountDeletionError
import com.mozgobolt.feature.user.domain.model.ActiveSessionInfo
import com.mozgobolt.feature.user.domain.model.SessionRevocationError
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.routing.dto.response.ActiveSessionsResponseDto
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ActiveSessionsRouteTest {
    private val json = Json { ignoreUnknownKeys = true }

    private class RecordingSessionService(
        var sessions: List<ActiveSessionInfo> = emptyList(),
        var revokeResult: AppResult<Unit, SessionRevocationError> = AppResult.Success(Unit),
    ) : UserSessionService {
        val revokedPairs = mutableListOf<Pair<Long, String>>()
        val refreshTokenFamilyByUserAndToken = mutableMapOf<Pair<Long, String>, String>()

        override suspend fun logoutUser(
            userId: Long,
            familyId: String,
        ) = Unit

        override suspend fun logoutAllSessions(userId: Long) = Unit

        override suspend fun listActiveSessions(
            userId: Long,
            currentFamilyId: String,
        ): List<ActiveSessionInfo> = sessions

        override suspend fun revokeSession(
            userId: Long,
            familyId: String,
        ): AppResult<Unit, SessionRevocationError> {
            revokedPairs += userId to familyId
            return revokeResult
        }

        override suspend fun findRefreshTokenFamilyId(
            userId: Long,
            rawRefreshToken: String,
        ): String? = refreshTokenFamilyByUserAndToken[userId to rawRefreshToken]

        override suspend fun deleteAccount(
            userId: Long,
            currentPassword: String,
        ): AppResult<Unit, AccountDeletionError> = AppResult.Success(Unit)
    }

    private fun Application.installSessionRoutes(sessionService: RecordingSessionService) {
        val fakeUserService = FakeUserService()
        installTestModules()
        routing {
            apiV1 {
                authRoutes(
                    userService = fakeUserService,
                    userSessionService = sessionService,
                    idempotencyStore = FakeIdempotencyStore(),
                    preparedAccountOperations = fakeUserService,
                    dpopVerifier = DpopProofVerifier(InMemoryDpopReplayCache()),
                )
            }
        }
    }

    @Test
    fun `unauthenticated requests and unknown roles are rejected without calling service`() =
        testApplication {
            configureTestEnvironment()
            val sessionService = RecordingSessionService()
            application { installSessionRoutes(sessionService) }
            val unknownRoleToken = testAccessTokenFor(userId = 99L, role = "ADMIN")
            val targetFamilyId = UUID.randomUUID().toString()

            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/auth/sessions").status)
            assertEquals(HttpStatusCode.Unauthorized, client.delete("/api/v1/auth/sessions/$targetFamilyId").status)

            val forbiddenList =
                client.get("/api/v1/auth/sessions") {
                    header(HttpHeaders.Authorization, "Bearer $unknownRoleToken")
                }
            val forbiddenDelete =
                client.delete("/api/v1/auth/sessions/$targetFamilyId") {
                    header(HttpHeaders.Authorization, "Bearer $unknownRoleToken")
                }

            assertEquals(HttpStatusCode.Forbidden, forbiddenList.status)
            assertEquals(HttpStatusCode.Forbidden, forbiddenDelete.status)
            assertTrue(sessionService.revokedPairs.isEmpty())
        }

    @Test
    fun `GET sessions returns active sessions with current and DPoP flags`() =
        testApplication {
            configureTestEnvironment()
            val currentFamilyId = UUID.randomUUID().toString()
            val otherFamilyId = UUID.randomUUID().toString()
            val now = Instant.parse("2026-12-26T20:00:00Z")
            val sessionService =
                RecordingSessionService(
                    sessions =
                        listOf(
                            ActiveSessionInfo(
                                familyId = currentFamilyId,
                                createdAt = now.minusSeconds(3_600),
                                lastUsedAt = now,
                                expiresAt = now.plusSeconds(86_400),
                                userAgentSummary = "Chrome on macOS",
                                isDpopBound = true,
                                isCurrent = true,
                            ),
                            ActiveSessionInfo(
                                familyId = otherFamilyId,
                                createdAt = now.minusSeconds(7_200),
                                lastUsedAt = now.minusSeconds(600),
                                expiresAt = now.plusSeconds(80_000),
                                userAgentSummary = "MozgoBolt App on Android",
                                isDpopBound = false,
                                isCurrent = false,
                            ),
                        ),
                )
            application { installSessionRoutes(sessionService) }
            val accessToken = testAccessTokenFor(userId = 42L, role = UserRole.BUYER.name, familyId = currentFamilyId)

            val response =
                client.get("/api/v1/auth/sessions") {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = json.decodeFromString<ActiveSessionsResponseDto>(response.bodyAsText())
            assertEquals(2, body.sessions.size)
            assertTrue(body.sessions[0].isCurrent)
            assertTrue(body.sessions[0].isDpopBound)
            assertFalse(body.sessions[1].isCurrent)
            assertFalse(body.sessions[1].isDpopBound)
        }

    @Test
    fun `DELETE another session revokes target family and preserves caller refresh cookie`() =
        testApplication {
            configureTestEnvironment()
            val currentFamilyId = UUID.randomUUID().toString()
            val otherFamilyId = UUID.randomUUID().toString()
            val sessionService = RecordingSessionService()
            application { installSessionRoutes(sessionService) }
            val accessToken = testAccessTokenFor(userId = 42L, role = UserRole.BUYER.name, familyId = currentFamilyId)

            val response =
                client.delete("/api/v1/auth/sessions/$otherFamilyId") {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                    header("X-Auth-Transport", "cookie")
                }

            assertEquals(HttpStatusCode.NoContent, response.status)
            assertEquals(listOf(42L to otherFamilyId), sessionService.revokedPairs)
            val setCookieHeaders = response.headers.getAll(HttpHeaders.SetCookie).orEmpty()
            val setCookie = setCookieHeaders.joinToString(";")
            assertFalse("__Host-refresh_token=" in setCookie)
        }

    @Test
    fun `DELETE current session in cookie mode clears refresh token cookie`() =
        testApplication {
            configureTestEnvironment()
            val currentFamilyId = UUID.randomUUID().toString()
            val sessionService = RecordingSessionService()
            application { installSessionRoutes(sessionService) }
            val accessToken = testAccessTokenFor(userId = 42L, role = UserRole.BUYER.name, familyId = currentFamilyId)

            val response =
                client.delete("/api/v1/auth/sessions/$currentFamilyId") {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                    header("X-Auth-Transport", "cookie")
                }

            assertEquals(HttpStatusCode.NoContent, response.status)
            assertEquals(listOf(42L to currentFamilyId), sessionService.revokedPairs)
            val setCookieHeaders = response.headers.getAll(HttpHeaders.SetCookie).orEmpty()
            val setCookie = setCookieHeaders.joinToString(";")
            assertTrue("__Host-refresh_token=" in setCookie && "Max-Age=0" in setCookie)
        }

    @Test
    fun `DELETE current session clears matching refresh cookie and preserves different-family cookie`() =
        testApplication {
            configureTestEnvironment()
            val currentFamilyId = UUID.randomUUID().toString()
            val newerFamilyId = UUID.randomUUID().toString()
            val matchingCookie = "rt-${UUID.randomUUID()}"
            val newerCookie = "rt-${UUID.randomUUID()}"
            val sessionService =
                RecordingSessionService().apply {
                    refreshTokenFamilyByUserAndToken[42L to matchingCookie] = currentFamilyId
                    refreshTokenFamilyByUserAndToken[42L to newerCookie] = newerFamilyId
                }
            application { installSessionRoutes(sessionService) }
            val accessToken = testAccessTokenFor(userId = 42L, role = UserRole.BUYER.name, familyId = currentFamilyId)

            val matchingResponse =
                client.delete("/api/v1/auth/sessions/$currentFamilyId") {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$matchingCookie")
                }
            assertEquals(HttpStatusCode.NoContent, matchingResponse.status)
            val matchingSetCookieHeaders = matchingResponse.headers.getAll(HttpHeaders.SetCookie).orEmpty()
            val matchingSetCookie = matchingSetCookieHeaders.joinToString(";")
            assertTrue("__Host-refresh_token=" in matchingSetCookie && "Max-Age=0" in matchingSetCookie)

            val mismatchedResponse =
                client.delete("/api/v1/auth/sessions/$currentFamilyId") {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                    header("X-Auth-Transport", "cookie")
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$newerCookie")
                }
            assertEquals(HttpStatusCode.NoContent, mismatchedResponse.status)
            val mismatchedSetCookieHeaders = mismatchedResponse.headers.getAll(HttpHeaders.SetCookie).orEmpty()
            val mismatchedSetCookie = mismatchedSetCookieHeaders.joinToString(";")
            assertFalse("__Host-refresh_token=" in mismatchedSetCookie)
        }

    @Test
    fun `DELETE session rejects malformed UUID with 400 and maps missing session to 404`() =
        testApplication {
            configureTestEnvironment()
            val sessionService =
                RecordingSessionService(revokeResult = AppResult.Error(SessionRevocationError.SESSION_NOT_FOUND))
            application { installSessionRoutes(sessionService) }
            val accessToken = testAccessTokenFor(userId = 42L, role = UserRole.BUYER.name)

            val invalidIdResponse =
                client.delete("/api/v1/auth/sessions/not-a-uuid") {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                }
            val missingResponse =
                client.delete("/api/v1/auth/sessions/${UUID.randomUUID()}") {
                    header(HttpHeaders.Authorization, "Bearer $accessToken")
                }

            assertEquals(HttpStatusCode.BadRequest, invalidIdResponse.status)
            assertEquals(
                "INVALID_SESSION_ID",
                json.decodeFromString<ProblemDetails>(invalidIdResponse.bodyAsText()).code,
            )
            assertEquals(HttpStatusCode.NotFound, missingResponse.status)
            assertEquals("SESSION_NOT_FOUND", json.decodeFromString<ProblemDetails>(missingResponse.bodyAsText()).code)
        }
}
