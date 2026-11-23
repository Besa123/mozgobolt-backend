/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.security

import com.auth0.jwt.JWT
import com.mozgobolt.core.TEST_JWT_AUDIENCE
import com.mozgobolt.core.TEST_JWT_ISSUER
import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.security.Ed25519JwtAlgorithm
import com.mozgobolt.core.data.security.Ed25519KeyCodec
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.data.security.PasswordServiceImpl
import com.mozgobolt.core.data.validator.StandardEmailValidator
import com.mozgobolt.core.domain.security.AuthConstants
import com.mozgobolt.core.domain.security.PasswordPolicy
import com.mozgobolt.core.domain.validation.DISPLAY_NAME_MAX_LENGTH
import com.mozgobolt.core.domain.validation.validateDisplayName
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.utility.functions.protectedApi
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SecurityHardeningRegressionTest {
    @Test
    fun `protected endpoint rejects valid-signature JWT missing application at+jwt typ header`() =
        testApplication {
            configureTestEnvironment()
            val keyPair = Ed25519KeyCodec.generateKeyPair()
            val tokenManager =
                JwtTokenManager(
                    activeKeyId = "v1",
                    signingPrivateKey = keyPair.private,
                    verificationKeys = mapOf("v1" to keyPair.public),
                    audience = TEST_JWT_AUDIENCE,
                    issuer = TEST_JWT_ISSUER,
                    tokenHashKey = UUID.randomUUID().toString(),
                )
            application {
                installTestModules(tokenManager = tokenManager)
                routing {
                    apiV1 {
                        protectedApi {
                            get("/ping-auth") { call.respondText("ok") }
                        }
                    }
                }
            }

            val tokenMissingTyp =
                JWT
                    .create()
                    .withKeyId("v1")
                    .withAudience(TEST_JWT_AUDIENCE)
                    .withIssuer(TEST_JWT_ISSUER)
                    .withClaim(AuthConstants.CLAIM_USER_ID, 1L)
                    .withClaim(AuthConstants.CLAIM_TOKEN_TYPE, AuthConstants.TOKEN_TYPE_ACCESS)
                    .withClaim(AuthConstants.CLAIM_TOKEN_FAMILY_ID, "fam-1")
                    .withExpiresAt(Instant.now().plusSeconds(300))
                    .sign(Ed25519JwtAlgorithm(keyPair.private, mapOf("v1" to keyPair.public)))

            val refreshToken = tokenManager.generateRefreshToken(userId = 1L, issuedAt = Instant.now()).token

            val missingTypResponse = client.get("/api/v1/ping-auth") { bearerAuth(tokenMissingTyp) }
            val refreshAsAccessResponse = client.get("/api/v1/ping-auth") { bearerAuth(refreshToken) }

            assertEquals(HttpStatusCode.Unauthorized, missingTypResponse.status)
            assertEquals(EXPECTED_WWW_AUTHENTICATE, missingTypResponse.headers[HttpHeaders.WWWAuthenticate])
            assertEquals(HttpStatusCode.Unauthorized, refreshAsAccessResponse.status)
            assertEquals(EXPECTED_WWW_AUTHENTICATE, refreshAsAccessResponse.headers[HttpHeaders.WWWAuthenticate])
        }

    @Test
    fun `protected endpoint emits RFC 6750 WWW-Authenticate Bearer challenge on 401`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        protectedApi {
                            get("/ping-auth") { call.respondText("ok") }
                        }
                    }
                }
            }

            val missingAuthResponse = client.get("/api/v1/ping-auth")
            val invalidAuthResponse =
                client.get("/api/v1/ping-auth") {
                    bearerAuth("invalid-jwt-value")
                }

            assertEquals(HttpStatusCode.Unauthorized, missingAuthResponse.status)
            assertEquals(EXPECTED_WWW_AUTHENTICATE, missingAuthResponse.headers[HttpHeaders.WWWAuthenticate])
            assertEquals(HttpStatusCode.Unauthorized, invalidAuthResponse.status)
            assertEquals(EXPECTED_WWW_AUTHENTICATE, invalidAuthResponse.headers[HttpHeaders.WWWAuthenticate])
        }

    @Test
    fun `PasswordPolicy and PasswordServiceImpl apply NFKC normalization consistently`() =
        runBlocking {
            val fullwidthCommon = "\uFF50\uFF41\uFF53\uFF53\uFF57\uFF4F\uFF52\uFF441234567"
            assertFalse(PasswordPolicy.isValid(fullwidthCommon))

            val pepper = UUID.randomUUID().toString()
            val service = PasswordServiceImpl(pepper)
            val fullwidthPass = "\uFF4D\uFF59-unique-pass-12345"
            val asciiPass = "my-unique-pass-12345"
            assertTrue(PasswordPolicy.isValid(fullwidthPass))

            val hash = service.hashPassword(fullwidthPass)
            assertTrue(service.verifyPassword(asciiPass, hash))
        }

    @Test
    fun `validateDisplayName rejects BiDi override and zero-width spoofing characters`() {
        assertTrue(validateDisplayName("Valid Name", DISPLAY_NAME_MAX_LENGTH).isEmpty())
        assertTrue(validateDisplayName("\u202Egpj.evil", DISPLAY_NAME_MAX_LENGTH).isNotEmpty())
        assertTrue(validateDisplayName("zero\u200Bwidth", DISPLAY_NAME_MAX_LENGTH).isNotEmpty())
    }

    @Test
    fun `StandardEmailValidator rejects oversized emails cleanly before regex work`() {
        val validator = StandardEmailValidator()
        val justOverMax = "${"a".repeat(243)}@example.com"
        val pathologicalOverMax = "user@${"a.".repeat(5_000)}1"

        assertTrue(validator.isValid("user@example.com"))
        assertFalse(validator.isValid(justOverMax))
        assertFalse(validator.isValid(pathologicalOverMax))
    }

    private companion object {
        const val EXPECTED_WWW_AUTHENTICATE =
            """Bearer realm="MozgoBolt", error="invalid_token", error_description="Token is not valid or has expired""""
    }
}
