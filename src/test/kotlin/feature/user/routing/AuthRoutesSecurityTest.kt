/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.auth0.jwt.JWT
import com.mozgobolt.core.TEST_JWT_AUDIENCE
import com.mozgobolt.core.TEST_JWT_ISSUER
import com.mozgobolt.core.TEST_JWT_SECRET
import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.testAccessTokenSessionValidator
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AuthRoutesSecurityTest {
    @Test
    fun `a valid access token is accepted`() =
        testApplication {
            configureTestEnvironment()
            application { installAuthRoutesTestApp(FakeUserService()) }

            val response = client.post(AuthPaths.LOGOUT_ALL) { bearerAuth(testAccessTokenFor(userId = 1)) }

            assertEquals(HttpStatusCode.NoContent, response.status)
        }

    @Test
    fun `access-token expiry follows database time under application clock skew`() =
        testApplication {
            configureTestEnvironment()
            var databaseNow = Instant.EPOCH
            val sessionValidator = testAccessTokenSessionValidator { databaseNow }
            val manager =
                JwtTokenManager(secret = TEST_JWT_SECRET, audience = TEST_JWT_AUDIENCE, issuer = TEST_JWT_ISSUER)
            val accessToken =
                manager.generateAccessToken(
                    userId = 1,
                    role = "BUYER",
                    familyId = "database-clock-family",
                    issuedAt = Instant.now().minus(Duration.ofMinutes(15)).minusSeconds(15),
                )
            val expiresAt = JWT.decode(accessToken).expiresAt.toInstant()
            assertTrue(expiresAt.isBefore(Instant.now()))
            val accessTokenStillValidToApplication =
                manager.generateAccessToken(
                    userId = 1,
                    role = "BUYER",
                    familyId = "database-clock-family",
                    issuedAt = Instant.now(),
                )
            val stillValidExpiresAt = JWT.decode(accessTokenStillValidToApplication).expiresAt.toInstant()
            assertTrue(stillValidExpiresAt.isAfter(Instant.now()))
            application {
                installAuthRoutesTestApp(
                    userService = FakeUserService(),
                    accessTokenSessionValidator = sessionValidator,
                )
            }

            databaseNow = expiresAt.minusSeconds(30)
            val activeAtDatabaseTime =
                client.post(AuthPaths.LOGOUT_ALL) {
                    bearerAuth(accessToken)
                }
            databaseNow = stillValidExpiresAt
            val expiredAtDatabaseTime =
                client.post(AuthPaths.LOGOUT_ALL) {
                    bearerAuth(accessTokenStillValidToApplication)
                }

            assertEquals(HttpStatusCode.NoContent, activeAtDatabaseTime.status)
            assertEquals(HttpStatusCode.Unauthorized, expiredAtDatabaseTime.status)
        }

    @Test
    fun `no Authorization header at all is rejected`() =
        testApplication {
            configureTestEnvironment()
            application { installAuthRoutesTestApp(FakeUserService()) }

            val response = client.post(AuthPaths.LOGOUT_ALL)

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals("UNAUTHORIZED", response.errorBody().code)
        }

    @Test
    fun `a refresh token presented as an access token is rejected`() =
        testApplication {
            configureTestEnvironment()
            application { installAuthRoutesTestApp(FakeUserService()) }
            val manager =
                JwtTokenManager(secret = TEST_JWT_SECRET, audience = TEST_JWT_AUDIENCE, issuer = TEST_JWT_ISSUER)
            val refreshToken = manager.generateRefreshToken(userId = 1, issuedAt = Instant.now()).token

            val response = client.post(AuthPaths.LOGOUT_ALL) { bearerAuth(refreshToken) }

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    @Test
    fun `a token signed with a different secret is rejected`() =
        testApplication {
            configureTestEnvironment()
            application { installAuthRoutesTestApp(FakeUserService()) }
            val otherManager =
                JwtTokenManager(
                    secret = "a-completely-different-secret",
                    audience = TEST_JWT_AUDIENCE,
                    issuer = TEST_JWT_ISSUER,
                )
            val forgedToken =
                otherManager.generateAccessToken(
                    userId = 1,
                    role = "BUYER",
                    familyId = "family",
                    issuedAt = Instant.now(),
                )

            val response = client.post(AuthPaths.LOGOUT_ALL) { bearerAuth(forgedToken) }

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    @Test
    fun `a malformed bearer token is rejected`() =
        testApplication {
            configureTestEnvironment()
            application { installAuthRoutesTestApp(FakeUserService()) }

            val response = client.post(AuthPaths.LOGOUT_ALL) { header("Authorization", "Bearer not-a-real-jwt") }

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }
}
