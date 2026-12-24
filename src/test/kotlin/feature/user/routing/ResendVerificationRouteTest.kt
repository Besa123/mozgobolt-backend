/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.feature.user.domain.model.VerifyEmailError
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ResendVerificationRouteTest {
    @Test
    fun `a valid access token resends the verification email for that user`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val response = client.post(AuthPaths.RESEND_VERIFICATION) { bearerAuth(testAccessTokenFor(userId = 7)) }

            assertEquals(HttpStatusCode.NoContent, response.status)
            assertEquals("", response.bodyAsText())
            assertNull(response.headers[HttpHeaders.ContentType])
            assertEquals(listOf(7L), userService.resendVerificationEmailCalls)
        }

    @Test
    fun `a retry with the same idempotency key replays the resend for the same user`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            val idempotencyStore = FakeIdempotencyStore()
            application { installAuthRoutesTestApp(userService, idempotencyStore) }
            val token = testAccessTokenFor(userId = 7)

            val first =
                client.post(AuthPaths.RESEND_VERIFICATION) {
                    bearerAuth(token)
                    header("Idempotency-Key", "resend-1")
                }
            val replay =
                client.post(AuthPaths.RESEND_VERIFICATION) {
                    bearerAuth(token)
                    header("Idempotency-Key", "resend-1")
                }

            assertEquals(HttpStatusCode.NoContent, first.status)
            assertEquals("", first.bodyAsText())
            assertNull(first.headers[HttpHeaders.ContentType])
            assertEquals(HttpStatusCode.NoContent, replay.status)
            assertEquals("", replay.bodyAsText())
            assertNull(replay.headers[HttpHeaders.ContentType])
            assertEquals("true", replay.headers["X-Idempotency-Replayed"])
            assertEquals(listOf(7L), userService.resendVerificationEmailCalls)
        }

    @Test
    fun `a resend idempotency key is isolated per user`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            val idempotencyStore = FakeIdempotencyStore()
            application { installAuthRoutesTestApp(userService, idempotencyStore) }

            val first =
                client.post(AuthPaths.RESEND_VERIFICATION) {
                    bearerAuth(testAccessTokenFor(userId = 7))
                    header("Idempotency-Key", "resend-2")
                }
            val secondUser =
                client.post(AuthPaths.RESEND_VERIFICATION) {
                    bearerAuth(testAccessTokenFor(userId = 8))
                    header("Idempotency-Key", "resend-2")
                }

            assertEquals(HttpStatusCode.NoContent, first.status)
            assertEquals(HttpStatusCode.NoContent, secondUser.status)
            assertEquals(null, secondUser.headers["X-Idempotency-Replayed"])
            assertEquals(listOf(7L, 8L), userService.resendVerificationEmailCalls)
        }

    @Test
    fun `without an access token the request is rejected`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val response = client.post(AuthPaths.RESEND_VERIFICATION)

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(emptyList(), userService.resendVerificationEmailCalls)
        }

    @Test
    fun `an already-verified account returns 409`() =
        testApplication {
            configureTestEnvironment()
            val userService =
                FakeUserService().apply {
                    resendVerificationEmailResult =
                        AppResult.Error(VerifyEmailError.ALREADY_VERIFIED)
                }
            application { installAuthRoutesTestApp(userService) }

            val response = client.post(AuthPaths.RESEND_VERIFICATION) { bearerAuth(testAccessTokenFor(userId = 7)) }

            assertEquals(HttpStatusCode.Conflict, response.status)
        }

    @Test
    fun `cooldown returns 429 with Retry-After and is not replay-cached`() =
        testApplication {
            configureTestEnvironment()
            val userService =
                FakeUserService().apply {
                    resendVerificationEmailResult = AppResult.Error(VerifyEmailError.COOLDOWN_ACTIVE)
                }
            val idempotencyStore = FakeIdempotencyStore()
            application { installAuthRoutesTestApp(userService, idempotencyStore) }
            val token = testAccessTokenFor(userId = 7)
            val key = UUID.randomUUID().toString()

            val first =
                client.post(AuthPaths.RESEND_VERIFICATION) {
                    bearerAuth(token)
                    header("Idempotency-Key", key)
                }

            assertEquals(HttpStatusCode.TooManyRequests, first.status)
            assertEquals("60", first.headers[HttpHeaders.RetryAfter])
            assertEquals("COOLDOWN_ACTIVE", first.errorBody().code)

            userService.resendVerificationEmailResult = AppResult.Success(Unit)
            val retry =
                client.post(AuthPaths.RESEND_VERIFICATION) {
                    bearerAuth(token)
                    header("Idempotency-Key", key)
                }

            assertEquals(HttpStatusCode.NoContent, retry.status)
            assertNull(retry.headers["X-Idempotency-Replayed"])
            assertEquals(listOf(7L, 7L), userService.resendVerificationEmailCalls)
        }

    @Test
    fun `resend verification enforces AUTH_LIMIT of 5 requests per minute`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }
            val token = testAccessTokenFor(userId = 7)

            val statuses =
                (1..6).map {
                    client.post(AuthPaths.RESEND_VERIFICATION) { bearerAuth(token) }.status
                }

            assertEquals(List(5) { HttpStatusCode.NoContent }, statuses.take(5))
            assertEquals(HttpStatusCode.TooManyRequests, statuses.last())
            assertEquals(5, userService.resendVerificationEmailCalls.size)
        }
}
