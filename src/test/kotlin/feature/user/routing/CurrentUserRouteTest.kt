/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.data.security.DpopProofVerifier
import com.mozgobolt.core.data.security.InMemoryDpopReplayCache
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.feature.user.domain.model.CurrentUserProfile
import com.mozgobolt.feature.user.domain.model.UserContactInfo
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.routing.dto.response.ContactInfoResponseDto
import com.mozgobolt.feature.user.routing.dto.response.CurrentUserResponseDto
import com.mozgobolt.feature.user.service.newHarness
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class CurrentUserRouteTest {
    @Test
    fun `authenticated buyer and vendor can load their current account`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val buyer =
                CurrentUserProfile(
                    id = 7,
                    email = "buyer@example.com",
                    name = "Buyer",
                    role = UserRole.BUYER,
                    emailVerified = true,
                    contactInfo =
                        UserContactInfo(
                            phoneNumber = "+36301234567",
                            phoneNumberVisible = true,
                            whatsappNumber = null,
                            whatsappVisible = false,
                            viberNumber = null,
                            viberVisible = false,
                            messengerUsername = null,
                            messengerVisible = false,
                        ),
                    version = 3L,
                )
            userService.findCurrentUserResult = buyer
            val buyerResponse =
                client.get(AuthPaths.CURRENT_USER) {
                    bearerAuth(testAccessTokenFor(userId = buyer.id, role = buyer.role.name))
                }

            assertEquals(HttpStatusCode.OK, buyerResponse.status)
            assertEquals("\"v3\"", buyerResponse.headers[HttpHeaders.ETag])
            assertEquals(
                CurrentUserResponseDto(
                    id = 7L,
                    email = buyer.email,
                    name = buyer.name,
                    role = "BUYER",
                    emailVerified = true,
                    contactInfo =
                        ContactInfoResponseDto(
                            phoneNumber = "+36301234567",
                            phoneNumberVisible = true,
                            whatsappNumber = null,
                            whatsappVisible = false,
                            viberNumber = null,
                            viberVisible = false,
                            messengerUsername = null,
                            messengerVisible = false,
                        ),
                ),
                Json.decodeFromString<CurrentUserResponseDto>(buyerResponse.bodyAsText()),
            )

            val vendor =
                CurrentUserProfile(
                    id = 8,
                    email = "vendor@example.com",
                    name = "Vendor",
                    role = UserRole.VENDOR,
                    emailVerified = false,
                    contactInfo =
                        UserContactInfo(
                            phoneNumber = null,
                            phoneNumberVisible = false,
                            whatsappNumber = "+491701234567",
                            whatsappVisible = true,
                            viberNumber = null,
                            viberVisible = false,
                            messengerUsername = "vendor.driver",
                            messengerVisible = true,
                        ),
                )
            userService.findCurrentUserResult = vendor
            val vendorResponse =
                client.get(AuthPaths.CURRENT_USER) {
                    bearerAuth(testAccessTokenFor(userId = vendor.id, role = vendor.role.name))
                }

            assertEquals(HttpStatusCode.OK, vendorResponse.status)
            assertEquals(
                CurrentUserResponseDto(
                    id = 8L,
                    email = vendor.email,
                    name = vendor.name,
                    role = "VENDOR",
                    emailVerified = false,
                    contactInfo =
                        ContactInfoResponseDto(
                            phoneNumber = null,
                            phoneNumberVisible = false,
                            whatsappNumber = "+491701234567",
                            whatsappVisible = true,
                            viberNumber = null,
                            viberVisible = false,
                            messengerUsername = "vendor.driver",
                            messengerVisible = true,
                        ),
                ),
                Json.decodeFromString<CurrentUserResponseDto>(vendorResponse.bodyAsText()),
            )
            assertEquals(listOf(buyer.id, vendor.id), userService.findCurrentUserCalls)
        }

    @Test
    fun `unauthenticated request is rejected`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val response = client.get(AuthPaths.CURRENT_USER)

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(emptyList(), userService.findCurrentUserCalls)
        }

    @Test
    fun `missing authenticated user returns not found`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val response =
                client.get(AuthPaths.CURRENT_USER) {
                    bearerAuth(testAccessTokenFor(userId = 99))
                }

            assertEquals(HttpStatusCode.NotFound, response.status)
            assertEquals("USER_NOT_FOUND", response.errorBody().code)
        }

    @Test
    fun `if-none-match matching current user version returns 304 with ETag`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            userService.findCurrentUserResult =
                CurrentUserProfile(
                    id = 7,
                    email = "buyer@example.com",
                    name = "Buyer",
                    role = UserRole.BUYER,
                    emailVerified = true,
                    contactInfo =
                        UserContactInfo(
                            phoneNumber = null,
                            phoneNumberVisible = false,
                            whatsappNumber = null,
                            whatsappVisible = false,
                            viberNumber = null,
                            viberVisible = false,
                            messengerUsername = null,
                            messengerVisible = false,
                            version = 2L,
                        ),
                    version = 2L,
                )
            application { installAuthRoutesTestApp(userService) }

            val notModified =
                client.get(AuthPaths.CURRENT_USER) {
                    bearerAuth(testAccessTokenFor(userId = 7, role = "BUYER"))
                    header(HttpHeaders.IfNoneMatch, "\"v2\"")
                }

            assertEquals(HttpStatusCode.NotModified, notModified.status)
            assertEquals("\"v2\"", notModified.headers[HttpHeaders.ETag])
        }

    @Test
    fun `verifying email bumps ETag so stale If-None-Match v1 returns 200 with v2`() =
        testApplication {
            configureTestEnvironment()
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "verify-etag@example.com",
                    password = UUID.randomUUID().toString(),
                    verified = false,
                    role = UserRole.BUYER,
                )
            val rawToken = UUID.randomUUID().toString()
            harness.repository.createVerificationToken(
                userId = user.id,
                token = harness.tokenManager.hashTokenForStorage(rawToken),
                expiresAt = Instant.now().plusSeconds(3600),
            )
            application {
                installTestModules()
                routing {
                    apiV1 {
                        authRoutes(
                            userService = harness.service,
                            userSessionService = harness.sessionService,
                            idempotencyStore = FakeIdempotencyStore(),
                            preparedAccountOperations = FakeUserService(),
                            dpopVerifier = DpopProofVerifier(InMemoryDpopReplayCache()),
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = user.id, role = user.role.name)

            val beforeVerify = client.get(AuthPaths.CURRENT_USER) { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, beforeVerify.status)
            assertEquals("\"v1\"", beforeVerify.headers[HttpHeaders.ETag])
            assertEquals(false, Json.decodeFromString<CurrentUserResponseDto>(beforeVerify.bodyAsText()).emailVerified)

            harness.service.verifyEmail(rawToken).fold(
                onSuccess = {},
                onError = { error("expected email verification to succeed, got $it") },
            )

            val afterVerify =
                client.get(AuthPaths.CURRENT_USER) {
                    bearerAuth(token)
                    header(HttpHeaders.IfNoneMatch, "\"v1\"")
                }
            assertEquals(HttpStatusCode.OK, afterVerify.status)
            assertEquals("\"v2\"", afterVerify.headers[HttpHeaders.ETag])
            assertEquals(true, Json.decodeFromString<CurrentUserResponseDto>(afterVerify.bodyAsText()).emailVerified)
        }
}
