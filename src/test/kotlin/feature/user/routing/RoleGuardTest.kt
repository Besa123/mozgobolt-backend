/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.auth0.jwt.JWT
import com.auth0.jwt.JWTCreator
import com.mozgobolt.core.TEST_JWT_AUDIENCE
import com.mozgobolt.core.TEST_JWT_ISSUER
import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.security.Ed25519JwtAlgorithm
import com.mozgobolt.core.data.security.Ed25519KeyCodec
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.domain.security.AuthConstants
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.dto.response.PROBLEM_JSON_CONTENT_TYPE
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.testAccessTokenSessionValidator
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.feature.user.domain.model.UserRole
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.intercept
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.security.KeyPair
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RoleGuardTest {
    @Test
    fun `vendorOnly allows VENDOR and rejects BUYER unknown role and unauthenticated callers`() =
        testApplication {
            configureTestEnvironment()
            val handlerHits = AtomicInteger(0)
            application {
                installTestModules()
                routing {
                    protectedApi {
                        vendorOnly {
                            get("/vendor-only") {
                                handlerHits.incrementAndGet()
                                call.respondText("ok")
                            }
                        }
                    }
                }
            }

            val vendorResponse =
                client.get("/vendor-only") {
                    bearerAuth(testAccessTokenFor(userId = 1, role = "VENDOR"))
                }
            val buyerResponse =
                client.get("/vendor-only") {
                    bearerAuth(testAccessTokenFor(userId = 2, role = "BUYER"))
                }
            val unknownRoleResponse =
                client.get("/vendor-only") {
                    bearerAuth(testAccessTokenFor(userId = 3, role = "UNKNOWN_ROLE"))
                }
            val unauthenticatedResponse = client.get("/vendor-only")

            assertEquals(HttpStatusCode.OK, vendorResponse.status)
            assertEquals(1, handlerHits.get())
            assertForbidden(buyerResponse)
            assertForbidden(unknownRoleResponse)
            assertEquals(1, handlerHits.get(), "rejected callers must not execute the handler body")
            assertEquals(HttpStatusCode.Unauthorized, unauthenticatedResponse.status)
            assertEquals("UNAUTHORIZED", unauthenticatedResponse.decodeError().code)
        }

    @Test
    fun `buyerOnly allows BUYER and rejects VENDOR and unknown role without executing handler`() =
        testApplication {
            configureTestEnvironment()
            val handlerHits = AtomicInteger(0)
            application {
                installTestModules()
                routing {
                    protectedApi {
                        buyerOnly {
                            get("/buyer-only") {
                                handlerHits.incrementAndGet()
                                call.respondText("ok")
                            }
                        }
                    }
                }
            }

            val buyerResponse =
                client.get("/buyer-only") {
                    bearerAuth(testAccessTokenFor(userId = 1, role = "BUYER"))
                }
            val vendorResponse =
                client.get("/buyer-only") {
                    bearerAuth(testAccessTokenFor(userId = 2, role = "VENDOR"))
                }
            val unknownRoleResponse =
                client.get("/buyer-only") {
                    bearerAuth(testAccessTokenFor(userId = 3, role = "UNKNOWN_ROLE"))
                }

            assertEquals(HttpStatusCode.OK, buyerResponse.status)
            assertEquals(1, handlerHits.get())
            assertForbidden(vendorResponse)
            assertForbidden(unknownRoleResponse)
            assertEquals(1, handlerHits.get(), "rejected callers must not execute the handler body")
        }

    @Test
    fun `anyAuthenticatedRole allows BUYER and VENDOR and rejects unknown role without executing handler`() =
        testApplication {
            configureTestEnvironment()
            val handlerHits = AtomicInteger(0)
            application {
                installTestModules()
                routing {
                    protectedApi {
                        anyAuthenticatedRole {
                            get("/any-role") {
                                handlerHits.incrementAndGet()
                                call.respondText("ok")
                            }
                        }
                    }
                }
            }

            val buyerResponse =
                client.get("/any-role") {
                    bearerAuth(testAccessTokenFor(userId = 1, role = "BUYER"))
                }
            val vendorResponse =
                client.get("/any-role") {
                    bearerAuth(testAccessTokenFor(userId = 2, role = "VENDOR"))
                }
            val unknownRoleResponse =
                client.get("/any-role") {
                    bearerAuth(testAccessTokenFor(userId = 3, role = "UNKNOWN_ROLE"))
                }

            assertEquals(HttpStatusCode.OK, buyerResponse.status)
            assertEquals(HttpStatusCode.OK, vendorResponse.status)
            assertEquals(2, handlerHits.get())
            assertForbidden(unknownRoleResponse)
            assertEquals(2, handlerHits.get(), "rejected callers must not execute the handler body")
        }

    @Test
    fun `vendorOnly and anyAuthenticatedRole reject JWT missing role claim without executing handler`() =
        testApplication {
            configureTestEnvironment()
            val fixture = newTokenFixture()
            val handlerHits = AtomicInteger(0)
            application {
                installTestModules(tokenManager = fixture.tokenManager)
                routing {
                    protectedApi {
                        vendorOnly {
                            get("/vendor-missing-role") {
                                handlerHits.incrementAndGet()
                                call.respondText("ok")
                            }
                        }
                        anyAuthenticatedRole {
                            get("/any-missing-role") {
                                handlerHits.incrementAndGet()
                                call.respondText("ok")
                            }
                        }
                    }
                }
            }

            val tokenMissingRole = craftAccessToken(fixture.keyPair, fixture.keyId)

            val vendorResponse = client.get("/vendor-missing-role") { bearerAuth(tokenMissingRole) }
            val anyRoleResponse = client.get("/any-missing-role") { bearerAuth(tokenMissingRole) }

            assertForbidden(vendorResponse)
            assertForbidden(anyRoleResponse)
            assertEquals(0, handlerHits.get(), "missing-role callers must not execute the handler body")
        }

    @Suppress("DEPRECATION")
    @Test
    fun `blank lowercase and non-string role claims return 403 FORBIDDEN without running child Call interceptors`() =
        testApplication {
            configureTestEnvironment()
            val fixture = newTokenFixture()
            val childInterceptHits = AtomicInteger(0)
            val handlerHits = AtomicInteger(0)
            application {
                installTestModules(tokenManager = fixture.tokenManager)
                routing {
                    protectedApi {
                        vendorOnly {
                            intercept(ApplicationCallPipeline.Call) {
                                childInterceptHits.incrementAndGet()
                            }
                            get("/strict-role-claims") {
                                handlerHits.incrementAndGet()
                                call.respondText("ok")
                            }
                        }
                    }
                }
            }

            val blankRoleToken =
                craftAccessToken(fixture.keyPair, fixture.keyId) {
                    withClaim(AuthConstants.CLAIM_USER_ROLE, "")
                }
            val lowercaseRoleToken =
                craftAccessToken(fixture.keyPair, fixture.keyId) {
                    withClaim(AuthConstants.CLAIM_USER_ROLE, "vendor")
                }
            val nonStringRoleToken =
                craftAccessToken(fixture.keyPair, fixture.keyId) {
                    withClaim(AuthConstants.CLAIM_USER_ROLE, 123)
                }

            assertForbidden(client.get("/strict-role-claims") { bearerAuth(blankRoleToken) })
            assertForbidden(client.get("/strict-role-claims") { bearerAuth(lowercaseRoleToken) })
            assertForbidden(client.get("/strict-role-claims") { bearerAuth(nonStringRoleToken) })
            assertEquals(0, childInterceptHits.get(), "child Call interceptor must be short-circuited")
            assertEquals(0, handlerHits.get(), "handler body must not execute")
        }

    @Suppress("DEPRECATION")
    @Test
    fun `role wrapper misconfigured outside protectedApi fails closed with 401 and skips child Call interceptors`() =
        testApplication {
            configureTestEnvironment()
            val childInterceptHits = AtomicInteger(0)
            val handlerHits = AtomicInteger(0)
            application {
                installTestModules()
                routing {
                    vendorOnly {
                        intercept(ApplicationCallPipeline.Call) {
                            childInterceptHits.incrementAndGet()
                        }
                        get("/unprotected-vendor") {
                            handlerHits.incrementAndGet()
                            call.respondText("ok")
                        }
                    }
                    anyAuthenticatedRole {
                        intercept(ApplicationCallPipeline.Call) {
                            childInterceptHits.incrementAndGet()
                        }
                        get("/unprotected-any") {
                            handlerHits.incrementAndGet()
                            call.respondText("ok")
                        }
                    }
                }
            }

            val validVendorToken = testAccessTokenFor(userId = 1, role = "VENDOR")
            val noTokenVendor = client.get("/unprotected-vendor")
            val withTokenVendor = client.get("/unprotected-vendor") { bearerAuth(validVendorToken) }
            val noTokenAny = client.get("/unprotected-any")
            val withTokenAny = client.get("/unprotected-any") { bearerAuth(validVendorToken) }

            assertUnauthorizedWithoutChallenge(noTokenVendor)
            assertUnauthorizedWithoutChallenge(withTokenVendor)
            assertUnauthorizedWithoutChallenge(noTokenAny)
            assertUnauthorizedWithoutChallenge(withTokenAny)
            assertEquals(0, childInterceptHits.get(), "child Call interceptor must not execute")
            assertEquals(0, handlerHits.get(), "handler body must not execute")
        }

    @Test
    fun `invalid expired and revoked JWT inside protectedApi emits 401 with WWW-Authenticate challenge`() =
        testApplication {
            configureTestEnvironment()
            val fixture = newTokenFixture()
            var activeSessions = true
            val defaultValidator = testAccessTokenSessionValidator()
            application {
                installTestModules(
                    tokenManager = fixture.tokenManager,
                    accessTokenSessionValidator =
                        AccessTokenSessionValidator { userId, familyId, expiresAt ->
                            if (activeSessions) {
                                defaultValidator.remainingValidity(userId, familyId, expiresAt)
                            } else {
                                null
                            }
                        },
                )
                routing {
                    protectedApi {
                        vendorOnly {
                            get("/challenge-check") { call.respondText("ok") }
                        }
                    }
                }
            }

            val invalidTokenResponse =
                client.get("/challenge-check") { bearerAuth(UUID.randomUUID().toString()) }
            val expiredToken =
                fixture.tokenManager.generateAccessToken(
                    userId = 1,
                    role = "VENDOR",
                    familyId = UUID.randomUUID().toString(),
                    issuedAt = Instant.now().minusSeconds(3600),
                )
            val expiredTokenResponse = client.get("/challenge-check") { bearerAuth(expiredToken) }

            activeSessions = false
            val revokedToken =
                fixture.tokenManager.generateAccessToken(
                    userId = 1,
                    role = "VENDOR",
                    familyId = UUID.randomUUID().toString(),
                    issuedAt = Instant.now(),
                )
            val revokedTokenResponse = client.get("/challenge-check") { bearerAuth(revokedToken) }

            assertUnauthorizedWithChallenge(invalidTokenResponse)
            assertUnauthorizedWithChallenge(expiredTokenResponse)
            assertUnauthorizedWithChallenge(revokedTokenResponse)
        }

    @Test
    fun `requireRoles supports multi-role sets and nested route prefix blocks`() =
        testApplication {
            configureTestEnvironment()
            val nestedHandlerHits = AtomicInteger(0)
            application {
                installTestModules()
                routing {
                    protectedApi {
                        requireRoles(setOf(UserRole.BUYER, UserRole.VENDOR)) {
                            get("/multi-role") { call.respondText("ok") }
                        }
                        vendorOnly {
                            route("/prefix") {
                                get("/item") {
                                    nestedHandlerHits.incrementAndGet()
                                    call.respondText("nested-ok")
                                }
                            }
                        }
                    }
                }
            }

            val buyerToken = testAccessTokenFor(userId = 1, role = "BUYER")
            val vendorToken = testAccessTokenFor(userId = 2, role = "VENDOR")
            val unknownToken = testAccessTokenFor(userId = 3, role = "UNKNOWN_ROLE")

            assertEquals(HttpStatusCode.OK, client.get("/multi-role") { bearerAuth(buyerToken) }.status)
            assertEquals(HttpStatusCode.OK, client.get("/multi-role") { bearerAuth(vendorToken) }.status)
            assertForbidden(client.get("/multi-role") { bearerAuth(unknownToken) })

            assertEquals(HttpStatusCode.OK, client.get("/prefix/item") { bearerAuth(vendorToken) }.status)
            assertForbidden(client.get("/prefix/item") { bearerAuth(buyerToken) })
            assertEquals(1, nestedHandlerHits.get())
        }

    @Test
    fun `sibling role wrappers under the same protectedApi block do not interfere`() =
        testApplication {
            configureTestEnvironment()
            val vendorOneHits = AtomicInteger(0)
            val vendorTwoHits = AtomicInteger(0)
            val buyerHits = AtomicInteger(0)
            val anyHits = AtomicInteger(0)
            application {
                installTestModules()
                routing {
                    protectedApi {
                        vendorOnly {
                            get("/sibling-vendor-1") {
                                vendorOneHits.incrementAndGet()
                                call.respondText("vendor-1")
                            }
                        }
                        vendorOnly {
                            get("/sibling-vendor-2") {
                                vendorTwoHits.incrementAndGet()
                                call.respondText("vendor-2")
                            }
                        }
                        buyerOnly {
                            get("/sibling-buyer") {
                                buyerHits.incrementAndGet()
                                call.respondText("buyer")
                            }
                        }
                        anyAuthenticatedRole {
                            get("/sibling-any") {
                                anyHits.incrementAndGet()
                                call.respondText("any")
                            }
                        }
                    }
                }
            }

            val vendorToken = testAccessTokenFor(userId = 1, role = "VENDOR")
            val buyerToken = testAccessTokenFor(userId = 2, role = "BUYER")

            assertEquals(HttpStatusCode.OK, client.get("/sibling-vendor-1") { bearerAuth(vendorToken) }.status)
            assertEquals(HttpStatusCode.OK, client.get("/sibling-vendor-2") { bearerAuth(vendorToken) }.status)
            assertForbidden(client.get("/sibling-buyer") { bearerAuth(vendorToken) })
            assertEquals(HttpStatusCode.OK, client.get("/sibling-any") { bearerAuth(vendorToken) }.status)

            assertForbidden(client.get("/sibling-vendor-1") { bearerAuth(buyerToken) })
            assertForbidden(client.get("/sibling-vendor-2") { bearerAuth(buyerToken) })
            assertEquals(HttpStatusCode.OK, client.get("/sibling-buyer") { bearerAuth(buyerToken) }.status)
            assertEquals(HttpStatusCode.OK, client.get("/sibling-any") { bearerAuth(buyerToken) }.status)

            assertEquals(1, vendorOneHits.get())
            assertEquals(1, vendorTwoHits.get())
            assertEquals(1, buyerHits.get())
            assertEquals(2, anyHits.get())
        }

    @Test
    fun `requireRoles with empty set throws IllegalArgumentException`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    protectedApi {
                        assertFailsWith<IllegalArgumentException> {
                            requireRoles(emptySet()) {
                                get("/unreachable") { call.respondText("ok") }
                            }
                        }
                    }
                }
            }
            startApplication()
        }

    @Suppress("DEPRECATION")
    @Test
    fun `requireVerifiedEmail blocks both unverified BUYER and unverified VENDOR and allows verified callers`() =
        testApplication {
            configureTestEnvironment()
            val childInterceptHits = AtomicInteger(0)
            val handlerHits = AtomicInteger(0)
            val emailCheckCalls = AtomicInteger(0)
            val verifiedUsers = mutableSetOf<Long>()
            application {
                installTestModules()
                routing {
                    protectedApi {
                        anyAuthenticatedRole {
                            requireVerifiedEmail(
                                isUserEmailVerified = { userId ->
                                    emailCheckCalls.incrementAndGet()
                                    userId in verifiedUsers
                                },
                                message = "Verify email first",
                            ) {
                                intercept(ApplicationCallPipeline.Call) {
                                    childInterceptHits.incrementAndGet()
                                }
                                get("/verified-only") {
                                    handlerHits.incrementAndGet()
                                    call.respondText("ok")
                                }
                            }
                        }
                    }
                }
            }

            val buyerToken = testAccessTokenFor(userId = 1, role = "BUYER")
            val vendorToken = testAccessTokenFor(userId = 2, role = "VENDOR")

            val unverifiedBuyer = client.get("/verified-only") { bearerAuth(buyerToken) }
            val unverifiedVendor = client.get("/verified-only") { bearerAuth(vendorToken) }
            listOf(unverifiedBuyer, unverifiedVendor).forEach { response ->
                assertEquals(HttpStatusCode.Forbidden, response.status)
                assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
                val problem = response.decodeError()
                assertEquals("EMAIL_NOT_VERIFIED", problem.code)
                assertEquals("Verify email first", problem.detail)
            }
            assertEquals(0, childInterceptHits.get())
            assertEquals(0, handlerHits.get())
            assertEquals(2, emailCheckCalls.get())

            verifiedUsers += 1L
            verifiedUsers += 2L
            val verifiedBuyer = client.get("/verified-only") { bearerAuth(buyerToken) }
            val verifiedVendor = client.get("/verified-only") { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.OK, verifiedBuyer.status)
            assertEquals(HttpStatusCode.OK, verifiedVendor.status)
            assertEquals(2, childInterceptHits.get())
            assertEquals(2, handlerHits.get())
            assertEquals(4, emailCheckCalls.get())
        }

    @Suppress("DEPRECATION")
    @Test
    fun `requireVerifiedEmail misconfigured outside protectedApi fails closed with 401`() =
        testApplication {
            configureTestEnvironment()
            val childInterceptHits = AtomicInteger(0)
            val handlerHits = AtomicInteger(0)
            val emailCheckCalls = AtomicInteger(0)
            application {
                installTestModules()
                routing {
                    requireVerifiedEmail(
                        isUserEmailVerified = {
                            emailCheckCalls.incrementAndGet()
                            false
                        },
                        message = "Verify email first",
                    ) {
                        intercept(ApplicationCallPipeline.Call) {
                            childInterceptHits.incrementAndGet()
                        }
                        get("/unprotected-verified-email") {
                            handlerHits.incrementAndGet()
                            call.respondText("ok")
                        }
                    }
                }
            }

            val buyerToken = testAccessTokenFor(userId = 1, role = "BUYER")
            val noToken = client.get("/unprotected-verified-email")
            val withToken = client.get("/unprotected-verified-email") { bearerAuth(buyerToken) }

            assertUnauthorizedWithoutChallenge(noToken)
            assertUnauthorizedWithoutChallenge(withToken)
            assertEquals(0, childInterceptHits.get())
            assertEquals(0, handlerHits.get())
            assertEquals(0, emailCheckCalls.get())
        }

    private data class TokenFixture(
        val keyPair: KeyPair,
        val keyId: String,
        val tokenManager: JwtTokenManager,
    )

    private fun newTokenFixture(): TokenFixture {
        val keyPair = Ed25519KeyCodec.generateKeyPair()
        val keyId = UUID.randomUUID().toString()
        val tokenManager =
            JwtTokenManager(
                activeKeyId = keyId,
                signingPrivateKey = keyPair.private,
                verificationKeys = mapOf(keyId to keyPair.public),
                audience = TEST_JWT_AUDIENCE,
                issuer = TEST_JWT_ISSUER,
                tokenHashKey = UUID.randomUUID().toString(),
            )
        return TokenFixture(keyPair = keyPair, keyId = keyId, tokenManager = tokenManager)
    }

    private fun craftAccessToken(
        keyPair: KeyPair,
        keyId: String,
        configureClaims: JWTCreator.Builder.() -> Unit = {},
    ): String {
        val now = Instant.now()
        return JWT
            .create()
            .withHeader(mapOf("typ" to JwtTokenManager.ACCESS_TOKEN_JOSE_TYP))
            .withKeyId(keyId)
            .withAudience(TEST_JWT_AUDIENCE)
            .withIssuer(TEST_JWT_ISSUER)
            .withJWTId(UUID.randomUUID().toString())
            .withIssuedAt(now)
            .withNotBefore(now)
            .withExpiresAt(now.plusSeconds(300))
            .withClaim(AuthConstants.CLAIM_USER_ID, 1L)
            .withClaim(AuthConstants.CLAIM_TOKEN_FAMILY_ID, UUID.randomUUID().toString())
            .withClaim(AuthConstants.CLAIM_TOKEN_TYPE, AuthConstants.TOKEN_TYPE_ACCESS)
            .apply(configureClaims)
            .sign(
                Ed25519JwtAlgorithm(
                    signingPrivateKey = keyPair.private,
                    verificationKeys = mapOf(keyId to keyPair.public),
                    expectedJoseType = JwtTokenManager.ACCESS_TOKEN_JOSE_TYP,
                ),
            )
    }

    private suspend fun assertForbidden(response: HttpResponse) {
        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
        assertEquals("FORBIDDEN", response.decodeError().code)
    }

    private suspend fun assertUnauthorizedWithoutChallenge(response: HttpResponse) {
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
        assertEquals("UNAUTHORIZED", response.decodeError().code)
        assertNull(response.headers[HttpHeaders.WWWAuthenticate])
    }

    private suspend fun assertUnauthorizedWithChallenge(response: HttpResponse) {
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
        assertEquals("UNAUTHORIZED", response.decodeError().code)
        assertNotNull(response.headers[HttpHeaders.WWWAuthenticate])
    }

    private suspend fun HttpResponse.decodeError(): ProblemDetails = Json.decodeFromString(bodyAsText())
}
