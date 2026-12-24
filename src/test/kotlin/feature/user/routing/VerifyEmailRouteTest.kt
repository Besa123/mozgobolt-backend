/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.user.domain.model.VerifyEmailError
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals

class VerifyEmailRouteTest {
    @Test
    fun `a valid token in JSON body returns 204 with an empty body`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val response = postJson(AuthPaths.VERIFY_EMAIL, """{"token":"some-token"}""")

            assertEquals(HttpStatusCode.NoContent, response.status)
            assertEquals("", response.bodyAsText())
            assertEquals("some-token", userService.lastVerifyEmailToken)
        }

    @Test
    fun `GET verify-email no longer mutates state`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val response = client.get("${AuthPaths.VERIFY_EMAIL}?token=some-token")

            assertEquals(HttpStatusCode.MethodNotAllowed, response.status)
            assertEquals(null, userService.lastVerifyEmailToken)
        }

    @Test
    fun `a blank token returns 400 without calling the service`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val response = postJson(AuthPaths.VERIFY_EMAIL, """{"token":"   "}""")

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("VALIDATION_FAILED", response.errorBody().code)
            assertEquals(null, userService.lastVerifyEmailToken)
        }

    @Test
    fun `each VerifyEmailError maps to its documented status code`() {
        val expectedStatusByError =
            mapOf(
                VerifyEmailError.INVALID_TOKEN to HttpStatusCode.BadRequest,
                VerifyEmailError.EXPIRED_TOKEN to HttpStatusCode.Gone,
                VerifyEmailError.ALREADY_VERIFIED to HttpStatusCode.Conflict,
                VerifyEmailError.COOLDOWN_ACTIVE to HttpStatusCode.TooManyRequests,
            )
        assertEquals(VerifyEmailError.entries.toSet(), expectedStatusByError.keys)

        for ((error, expectedStatus) in expectedStatusByError) {
            testApplication {
                configureTestEnvironment()
                val userService = FakeUserService().apply { verifyEmailResult = AppResult.Error(error) }
                application { installAuthRoutesTestApp(userService) }

                val response = postJson(AuthPaths.VERIFY_EMAIL, """{"token":"some-token"}""")

                assertEquals(expectedStatus, response.status, "expected $error to map to $expectedStatus")
                assertEquals(error.name, response.errorBody().code)
            }
        }
    }
}
