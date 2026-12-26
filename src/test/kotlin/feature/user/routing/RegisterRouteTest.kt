/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.data.idempotency.IdempotencyScope
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.user.domain.model.RegisterError
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class RegisterRouteTest {
    @Test
    fun `a well-formed registration returns 202 with an empty body`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val response = postJson(AuthPaths.REGISTER, VALID_BODY)

            assertEquals(HttpStatusCode.Accepted, response.status)
            assertEquals(null, response.headers[HttpHeaders.Location])
            assertEquals("", response.bodyAsText())
            assertEquals("user@example.com", userService.lastCreateUserCall?.email)
        }

    @Test
    fun `a duplicate email returns an indistinguishable 202 to prevent account enumeration`() =
        testApplication {
            configureTestEnvironment()
            val userService =
                FakeUserService().apply {
                    createUserResult =
                        AppResult.Error(
                            RegisterError.ALREADY_EXISTS,
                        )
                }
            application { installAuthRoutesTestApp(userService) }

            val response = postJson(AuthPaths.REGISTER, VALID_BODY)

            assertEquals(HttpStatusCode.Accepted, response.status)
            assertEquals(null, response.headers[HttpHeaders.Location])
            assertEquals("", response.bodyAsText())
        }

    @Test
    fun `a weak password returns 400`() =
        testApplication {
            configureTestEnvironment()
            val userService =
                FakeUserService().apply {
                    createUserResult =
                        AppResult.Error(
                            RegisterError.WEAK_PASSWORD,
                        )
                }
            application { installAuthRoutesTestApp(userService) }

            val response =
                postJson(
                    AuthPaths.REGISTER,
                    """{"password":"weak","email":"user@example.com","name":"User","role":"BUYER",""" +
                        """"isAtLeast16":true}""",
                )

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("VALIDATION_FAILED", response.errorBody().code)
            assertEquals(null, userService.lastCreateUserCall)
        }

    @Test
    fun `a password check outage returns 503 and allows retry with the same idempotency key`() =
        testApplication {
            configureTestEnvironment()
            val userService =
                FakeUserService().apply {
                    createUserResult = AppResult.Error(RegisterError.PASSWORD_CHECK_UNAVAILABLE)
                }
            val idempotencyStore = FakeIdempotencyStore()
            application { installAuthRoutesTestApp(userService, idempotencyStore) }

            val first =
                postJson(AuthPaths.REGISTER, VALID_BODY) {
                    header("Idempotency-Key", "password-check-retry")
                }
            assertEquals(HttpStatusCode.ServiceUnavailable, first.status)
            assertEquals("PASSWORD_CHECK_UNAVAILABLE", first.errorBody().code)
            assertEquals(
                null,
                idempotencyStore.find(
                    IdempotencyScope(
                        principalScope = "anon:${idempotencyStore.hashAnonPrincipal("ip:localhost")}",
                        httpMethod = "POST",
                        routeTemplate = AuthPaths.REGISTER,
                        key = "password-check-retry",
                    ),
                ),
            )

            userService.createUserResult = AppResult.Success(Unit)
            val retry =
                postJson(AuthPaths.REGISTER, VALID_BODY) {
                    header("Idempotency-Key", "password-check-retry")
                }

            assertEquals(HttpStatusCode.Accepted, retry.status)
            assertEquals(2, userService.createUserCallCount)
        }

    @Test
    fun `an invalid email returns 400`() =
        testApplication {
            configureTestEnvironment()
            val userService =
                FakeUserService().apply {
                    createUserResult =
                        AppResult.Error(
                            RegisterError.INVALID_EMAIL,
                        )
                }
            application { installAuthRoutesTestApp(userService) }

            val response =
                postJson(
                    AuthPaths.REGISTER,
                    """{"password":"$SAMPLE_PASSWORD","email":"not-an-email","name":"User","role":"BUYER",""" +
                        """"isAtLeast16":true}""",
                )

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("INVALID_EMAIL", response.errorBody().code)
        }

    @Test
    fun `an invalid name from the use case returns 400`() =
        testApplication {
            configureTestEnvironment()
            val userService =
                FakeUserService().apply {
                    createUserResult = AppResult.Error(RegisterError.INVALID_NAME)
                }
            application { installAuthRoutesTestApp(userService) }

            val response = postJson(AuthPaths.REGISTER, VALID_BODY)

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("INVALID_NAME", response.errorBody().code)
        }

    @Test
    fun `a blank field fails DTO validation before the service is even called`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val response =
                postJson(
                    AuthPaths.REGISTER,
                    """{"password":"","email":"user@example.com","name":"User","role":"BUYER"}""",
                )

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("VALIDATION_FAILED", response.errorBody().code)
            assertEquals(null, userService.lastCreateUserCall, "the service must not be called for an invalid request")
        }

    @Test
    fun `a name with markup-like characters fails validation`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val response =
                postJson(
                    AuthPaths.REGISTER,
                    """{"password":"$SAMPLE_PASSWORD","email":"user@example.com","name":"<script>x</script>",""" +
                        """"role":"BUYER"}""",
                )

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("VALIDATION_FAILED", response.errorBody().code)
        }

    @Test
    fun `syntactically invalid json returns 400 instead of a 500`() =
        testApplication {
            configureTestEnvironment()
            application { installAuthRoutesTestApp(FakeUserService()) }

            val response = postJson(AuthPaths.REGISTER, """{"password": this is not valid json""")

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("MALFORMED_REQUEST", response.errorBody().code)
        }

    @Test
    fun `a body sent with the wrong content type returns 415 instead of a 500`() =
        testApplication {
            configureTestEnvironment()
            application { installAuthRoutesTestApp(FakeUserService()) }

            val response =
                client.post(AuthPaths.REGISTER) {
                    contentType(ContentType.Text.Plain)
                    setBody(VALID_BODY)
                }

            assertEquals(HttpStatusCode.UnsupportedMediaType, response.status)
            assertEquals("UNSUPPORTED_MEDIA_TYPE", response.errorBody().code)
            assertEquals("application/json", response.headers["Accept-Post"])
        }

    @Test
    fun `a request with no body at all returns 400 instead of a 500`() =
        testApplication {
            configureTestEnvironment()
            application { installAuthRoutesTestApp(FakeUserService()) }

            val response = client.post(AuthPaths.REGISTER) { contentType(ContentType.Application.Json) }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("MALFORMED_REQUEST", response.errorBody().code)
        }

    @Test
    fun `a body over the 1KB register limit is rejected with 413`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }
            val oversizedName = "a".repeat(2 * 1024)
            val oversizedRequestBody =
                """{"password":"$SAMPLE_PASSWORD","email":"user@example.com","name":"$oversizedName",""" +
                    """"role":"BUYER","isAtLeast16":true}"""

            val response = postJson(AuthPaths.REGISTER, oversizedRequestBody)

            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
            assertEquals(null, userService.lastCreateUserCall)
        }

    @Test
    fun `registering twice with the same idempotency key does not call the service twice`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val first = postJson(AuthPaths.REGISTER, VALID_BODY) { header("Idempotency-Key", "reg-key-1") }
            val second = postJson(AuthPaths.REGISTER, VALID_BODY) { header("Idempotency-Key", "reg-key-1") }

            assertEquals(HttpStatusCode.Accepted, first.status)
            assertEquals(HttpStatusCode.Accepted, second.status)
            assertEquals("true", second.headers["X-Idempotency-Replayed"])
            assertEquals(1, userService.createUserCallCount, "the handler must not run a second time on replay")
        }

    @Test
    fun `reusing the same idempotency key with a different email is rejected`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            postJson(
                AuthPaths.REGISTER,
                """{"password":"$SAMPLE_PASSWORD","email":"first@example.com","name":"User","role":"BUYER",""" +
                    """"isAtLeast16":true}""",
            ) {
                header("Idempotency-Key", "reg-key-1")
            }
            val second =
                postJson(
                    AuthPaths.REGISTER,
                    """{"password":"$SAMPLE_PASSWORD","email":"second@example.com","name":"User","role":"BUYER",""" +
                        """"isAtLeast16":true}""",
                ) {
                    header("Idempotency-Key", "reg-key-1")
                }

            assertEquals(HttpStatusCode.UnprocessableEntity, second.status)
        }

    @Test
    fun `missing or false isAtLeast16 fails validation before calling the service`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val falseAge =
                postJson(
                    AuthPaths.REGISTER,
                    """{"password":"$SAMPLE_PASSWORD","email":"user@example.com","name":"User","role":"BUYER",""" +
                        """"isAtLeast16":false}""",
                )
            val omittedAge =
                postJson(
                    AuthPaths.REGISTER,
                    """{"password":"$SAMPLE_PASSWORD","email":"user@example.com","name":"User","role":"BUYER"}""",
                )

            assertEquals(HttpStatusCode.BadRequest, falseAge.status)
            assertEquals("VALIDATION_FAILED", falseAge.errorBody().code)
            assertEquals(HttpStatusCode.BadRequest, omittedAge.status)
            assertEquals("VALIDATION_FAILED", omittedAge.errorBody().code)
            assertEquals(null, userService.lastCreateUserCall)
        }

    private companion object {
        val SAMPLE_PASSWORD: String = UUID.randomUUID().toString()
        val VALID_BODY: String =
            """{"password":"$SAMPLE_PASSWORD","email":"user@example.com","name":"User","role":"BUYER",""" +
                """"isAtLeast16":true}"""
    }
}
