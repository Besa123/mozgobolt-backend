/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.feature.user.domain.model.AccountDeletionError
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeleteAccountRouteTest {
    @Test
    fun `authenticated account deletion requires and forwards the current password`() =
        testApplication {
            configureTestEnvironment()
            val sessionService = FakeUserSessionService()
            application { installAuthRoutesTestApp(userSessionService = sessionService) }

            val response =
                client.post(AuthPaths.DELETE_ACCOUNT) {
                    bearerAuth(testAccessTokenFor(userId = 7))
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"current password"}""")
                }

            assertEquals(HttpStatusCode.NoContent, response.status)
            assertNull(response.headers[HttpHeaders.SetCookie])
            assertEquals(
                listOf(FakeUserSessionService.DeleteAccountCall(7, "current password")),
                sessionService.deleteAccountCalls,
            )
        }

    @Test
    fun `account deletion clears __Host-refresh_token cookie on 204 when owned or cookie transport without cookie`() =
        testApplication {
            configureTestEnvironment()
            val sessionService = FakeUserSessionService()
            val ownedCookie = "rt-${UUID.randomUUID()}"
            sessionService.refreshTokenFamilyByUserAndToken[7L to ownedCookie] = "fam-${UUID.randomUUID()}"
            application { installAuthRoutesTestApp(userSessionService = sessionService) }
            val accessToken = testAccessTokenFor(userId = 7)
            val password = UUID.randomUUID().toString()

            val byHeader =
                client.post(AuthPaths.DELETE_ACCOUNT) {
                    bearerAuth(accessToken)
                    header("X-Auth-Transport", "cookie")
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"$password"}""")
                }
            assertEquals(HttpStatusCode.NoContent, byHeader.status)
            val clearedByHeader = assertNotNull(byHeader.headers[HttpHeaders.SetCookie])
            assertTrue(clearedByHeader.contains("__Host-refresh_token="))
            assertTrue("max-age=0" in clearedByHeader.lowercase())

            val byCookie =
                client.post(AuthPaths.DELETE_ACCOUNT) {
                    bearerAuth(accessToken)
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$ownedCookie")
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"$password"}""")
                }
            assertEquals(HttpStatusCode.NoContent, byCookie.status)
            val clearedByCookie = assertNotNull(byCookie.headers[HttpHeaders.SetCookie])
            assertTrue(clearedByCookie.contains("__Host-refresh_token="))
            assertTrue("max-age=0" in clearedByCookie.lowercase())

            val unownedCookie =
                client.post(AuthPaths.DELETE_ACCOUNT) {
                    bearerAuth(accessToken)
                    header(HttpHeaders.Cookie, "__Host-refresh_token=rt-${UUID.randomUUID()}")
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"$password"}""")
                }
            assertEquals(HttpStatusCode.NoContent, unownedCookie.status)
            assertNull(unownedCookie.headers[HttpHeaders.SetCookie])
        }

    @Test
    fun `account deletion leaves __Host-refresh_token cookie untouched on error responses`() =
        testApplication {
            configureTestEnvironment()
            val sessionService = FakeUserSessionService()
            application { installAuthRoutesTestApp(userSessionService = sessionService) }
            val accessToken = testAccessTokenFor(userId = 7)
            val errorCases =
                listOf(
                    AccountDeletionError.INVALID_CREDENTIALS to HttpStatusCode.Unauthorized,
                    AccountDeletionError.USER_NOT_FOUND to HttpStatusCode.NotFound,
                    AccountDeletionError.LAST_COMPANY_ADMIN to HttpStatusCode.Conflict,
                    AccountDeletionError.LEGAL_HOLD_ACTIVE to HttpStatusCode.Conflict,
                )

            for ((error, expectedStatus) in errorCases) {
                sessionService.deleteAccountResult = AppResult.Error(error)
                val response =
                    client.post(AuthPaths.DELETE_ACCOUNT) {
                        bearerAuth(accessToken)
                        header("X-Auth-Transport", "cookie")
                        header(HttpHeaders.Cookie, "__Host-refresh_token=rt-${UUID.randomUUID()}")
                        contentType(ContentType.Application.Json)
                        setBody("""{"currentPassword":"${UUID.randomUUID()}"}""")
                    }
                assertEquals(expectedStatus, response.status)
                assertNull(response.headers[HttpHeaders.SetCookie], "Cookie must not be cleared on $error")
            }
        }

    @Test
    fun `unauthenticated account deletion is rejected`() =
        testApplication {
            configureTestEnvironment()
            val sessionService = FakeUserSessionService()
            application { installAuthRoutesTestApp(userSessionService = sessionService) }

            val response =
                client.post(AuthPaths.DELETE_ACCOUNT) {
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"current password"}""")
                }

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(emptyList(), sessionService.deleteAccountCalls)
        }

    @Test
    fun `account deletion returns conflict while the caller is the last company admin`() =
        testApplication {
            configureTestEnvironment()
            val sessionService = FakeUserSessionService()
            sessionService.deleteAccountResult = AppResult.Error(AccountDeletionError.LAST_COMPANY_ADMIN)
            application { installAuthRoutesTestApp(userSessionService = sessionService) }

            val response =
                client.post(AuthPaths.DELETE_ACCOUNT) {
                    bearerAuth(testAccessTokenFor(userId = 7))
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"current password"}""")
                }

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals("LAST_COMPANY_ADMIN", response.errorBody().code)
        }

    @Test
    fun `account deletion returns 409 LEGAL_HOLD_ACTIVE when caller is under a legal hold`() =
        testApplication {
            configureTestEnvironment()
            val sessionService = FakeUserSessionService()
            sessionService.deleteAccountResult = AppResult.Error(AccountDeletionError.LEGAL_HOLD_ACTIVE)
            application { installAuthRoutesTestApp(userSessionService = sessionService) }

            val response =
                client.post(AuthPaths.DELETE_ACCOUNT) {
                    bearerAuth(testAccessTokenFor(userId = 7))
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"${UUID.randomUUID()}"}""")
                }

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals("LEGAL_HOLD_ACTIVE", response.errorBody().code)
        }

    @Test
    fun `empty current password is rejected before the deletion service runs`() =
        testApplication {
            configureTestEnvironment()
            val sessionService = FakeUserSessionService()
            application { installAuthRoutesTestApp(userSessionService = sessionService) }

            val response =
                client.post(AuthPaths.DELETE_ACCOUNT) {
                    bearerAuth(testAccessTokenFor(userId = 7))
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":""}""")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(emptyList(), sessionService.deleteAccountCalls)
        }

    @Test
    fun `account deletion enforces AUTH_LIMIT of 5 requests per minute`() =
        testApplication {
            configureTestEnvironment()
            val sessionService = FakeUserSessionService()
            sessionService.deleteAccountResult = AppResult.Error(AccountDeletionError.INVALID_CREDENTIALS)
            application { installAuthRoutesTestApp(userSessionService = sessionService) }
            val token = testAccessTokenFor(userId = 7)
            val password = UUID.randomUUID().toString()

            val statuses =
                (1..6).map {
                    client
                        .post(AuthPaths.DELETE_ACCOUNT) {
                            bearerAuth(token)
                            contentType(ContentType.Application.Json)
                            setBody("""{"currentPassword":"$password"}""")
                        }.status
                }

            assertEquals(List(5) { HttpStatusCode.Unauthorized }, statuses.take(5))
            assertEquals(HttpStatusCode.TooManyRequests, statuses.last())
            assertEquals(5, sessionService.deleteAccountCalls.size)
        }
}
