/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.security.PasswordPolicy
import com.mozgobolt.feature.user.domain.model.AuthResponse
import com.mozgobolt.feature.user.domain.model.LoginError
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LoginRouteTest {
    @Test
    fun `correct credentials return 200 with both tokens`() =
        testApplication {
            configureTestEnvironment()
            val userService =
                FakeUserService().apply {
                    signInResult = AppResult.Success(AuthResponse(accessToken = "at", refreshToken = "rt"))
                }
            application { installAuthRoutesTestApp(userService) }

            val response = postJson(AuthPaths.LOGIN, VALID_BODY)

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.bodyAsText().contains("\"at\""))
            assertTrue(response.bodyAsText().contains("\"rt\""))
        }

    @Test
    fun `invalid credentials return a generic structured 401`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService().apply { signInResult = AppResult.Error(LoginError.INVALID_CREDENTIALS) }
            application { installAuthRoutesTestApp(userService) }

            val response = postJson(AuthPaths.LOGIN, """{"email":"user@example.com","password":"wrong"}""")

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals("INVALID_CREDENTIALS", response.errorBody().code)
        }

    @Test
    fun `a locked account returns uniform 401 INVALID_CREDENTIALS`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService().apply { signInResult = AppResult.Error(LoginError.ACCOUNT_LOCKED) }
            application { installAuthRoutesTestApp(userService) }

            val response = postJson(AuthPaths.LOGIN, VALID_BODY)

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals("INVALID_CREDENTIALS", response.errorBody().code)
        }

    @Test
    fun `a blank password fails validation before the service is called`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val response = postJson(AuthPaths.LOGIN, """{"email":"user@example.com","password":""}""")

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("VALIDATION_FAILED", response.errorBody().code)
        }

    @Test
    fun `a body over the 1KB login limit is rejected with 413`() =
        testApplication {
            configureTestEnvironment()
            application { installAuthRoutesTestApp(FakeUserService()) }
            val oversizedPassword = "a".repeat(2 * 1024)

            val response = postJson(AuthPaths.LOGIN, """{"email":"user@example.com","password":"$oversizedPassword"}""")

            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        }

    @Test
    fun `exceeding five login attempts in the rate limit window returns 429 from the limiter itself`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService().apply { signInResult = AppResult.Error(LoginError.INVALID_CREDENTIALS) }
            application { installAuthRoutesTestApp(userService) }

            val statuses = (1..6).map { postJson(AuthPaths.LOGIN, VALID_BODY).status }

            assertEquals(listOf(HttpStatusCode.Unauthorized), statuses.take(5).distinct())
            assertEquals(HttpStatusCode.TooManyRequests, statuses.last())
        }

    @Test
    fun `password over 128 chars and email containing NUL are rejected with 400 before signInUser runs`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }
            val overMaxPassword = "a".repeat(PasswordPolicy.MAX_LENGTH + 1)
            val runtimePassword = UUID.randomUUID().toString()

            val overPasswordResponse =
                postJson(AuthPaths.LOGIN, """{"email":"user@example.com","password":"$overMaxPassword"}""")
            val nulEmailResponse =
                postJson(AuthPaths.LOGIN, """{"email":"user\u0000@example.com","password":"$runtimePassword"}""")

            assertEquals(HttpStatusCode.BadRequest, overPasswordResponse.status)
            assertEquals("VALIDATION_FAILED", overPasswordResponse.errorBody().code)
            assertEquals(HttpStatusCode.BadRequest, nulEmailResponse.status)
            assertEquals("VALIDATION_FAILED", nulEmailResponse.errorBody().code)
            assertEquals(0, userService.signInCallCount)
        }

    private companion object {
        const val VALID_BODY = """{"email":"user@example.com","password":"Str0ngPassphrase1"}"""
    }
}
