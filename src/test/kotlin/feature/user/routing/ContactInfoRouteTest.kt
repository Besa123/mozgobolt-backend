/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.routing.dto.response.ProblemFieldError
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.feature.user.domain.model.ContactInfoError
import com.mozgobolt.feature.user.domain.model.UserContactInfo
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private const val REQUEST_BODY = """
    {
        "phoneNumber": "+36301234567",
        "phoneNumberVisible": true,
        "whatsappNumber": null,
        "whatsappVisible": true,
        "viberNumber": null,
        "viberVisible": true,
        "messengerUsername": null,
        "messengerVisible": true
    }
"""

class ContactInfoRouteTest {
    @Test
    fun `an authenticated user can update their contact info`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            userService.updateContactInfoResult =
                AppResult.Success(
                    UserContactInfo(
                        phoneNumber = "+36301234567",
                        phoneNumberVisible = true,
                        whatsappNumber = null,
                        whatsappVisible = true,
                        viberNumber = null,
                        viberVisible = true,
                        messengerUsername = null,
                        messengerVisible = true,
                        version = 2L,
                    ),
                )
            application { installAuthRoutesTestApp(userService) }

            val response =
                patchJson(AuthPaths.CONTACT_INFO, REQUEST_BODY) {
                    bearerAuth(testAccessTokenFor(userId = 7))
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("\"v2\"", response.headers[HttpHeaders.ETag])
            assertEquals(7L, userService.lastUpdateContactInfoCall?.userId)
            assertEquals(1L, userService.lastUpdateContactInfoCall?.expectedVersion)
            assertEquals(
                PatchField.Value("+36301234567"),
                userService.lastUpdateContactInfoCall?.patch?.phoneNumber,
            )
            assertEquals(PatchField.Null, userService.lastUpdateContactInfoCall?.patch?.whatsappNumber)
            assertEquals(PatchField.Value(true), userService.lastUpdateContactInfoCall?.patch?.whatsappVisible)
        }

    @Test
    fun `omitted fields and explicit nulls preserve three-state patch semantics`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val response =
                patchJson(
                    AuthPaths.CONTACT_INFO,
                    """{"phoneNumber":"+36301234567","whatsappNumber":null}""",
                ) {
                    bearerAuth(testAccessTokenFor(userId = 7))
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val patch = requireNotNull(userService.lastUpdateContactInfoCall?.patch)
            assertEquals(PatchField.Value("+36301234567"), patch.phoneNumber)
            assertEquals(PatchField.Omitted, patch.phoneNumberVisible)
            assertEquals(PatchField.Null, patch.whatsappNumber)
            assertEquals(PatchField.Omitted, patch.whatsappVisible)
            assertEquals(PatchField.Omitted, patch.viberNumber)
            assertEquals(PatchField.Omitted, patch.viberVisible)
            assertEquals(PatchField.Omitted, patch.messengerUsername)
            assertEquals(PatchField.Omitted, patch.messengerVisible)
        }

    @Test
    fun `explicit null on visibility boolean fails request validation with 400`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val fields = listOf("phoneNumberVisible", "whatsappVisible", "viberVisible", "messengerVisible")
            fields.forEach { field ->
                val response =
                    patchJson(
                        AuthPaths.CONTACT_INFO,
                        """{"$field":null}""",
                    ) {
                        bearerAuth(testAccessTokenFor(userId = 7))
                        header(HttpHeaders.IfMatch, "\"v1\"")
                    }

                assertEquals(HttpStatusCode.BadRequest, response.status)
                val problem = response.errorBody()
                assertEquals("VALIDATION_FAILED", problem.code)
                assertEquals(
                    listOf(
                        ProblemFieldError(
                            pointer = "/$field",
                            code = ValidationCodes.INVALID_VALUE,
                            detail = "$field cannot be null",
                        ),
                    ),
                    problem.errors,
                )
            }
            assertNull(userService.lastUpdateContactInfoCall)
        }

    @Test
    fun `an unauthenticated request is rejected`() =
        testApplication {
            configureTestEnvironment()
            application { installAuthRoutesTestApp(FakeUserService()) }

            val response = patchJson(AuthPaths.CONTACT_INFO, REQUEST_BODY)

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    @Test
    fun `an invalid contact value or visibility error is rejected with a bad request`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            userService.updateContactInfoResult = AppResult.Error(ContactInfoError.INVALID_PHONE_NUMBER)
            val invalidPhoneResponse =
                patchJson(AuthPaths.CONTACT_INFO, REQUEST_BODY) {
                    bearerAuth(testAccessTokenFor(userId = 7))
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }
            assertEquals(HttpStatusCode.BadRequest, invalidPhoneResponse.status)
            assertEquals("INVALID_PHONE_NUMBER", invalidPhoneResponse.errorBody().code)

            userService.updateContactInfoResult = AppResult.Error(ContactInfoError.INVALID_CONTACT_INFO)
            val invalidContactResponse =
                patchJson(AuthPaths.CONTACT_INFO, REQUEST_BODY) {
                    bearerAuth(testAccessTokenFor(userId = 7))
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }
            assertEquals(HttpStatusCode.BadRequest, invalidContactResponse.status)
            assertEquals("INVALID_CONTACT_INFO", invalidContactResponse.errorBody().code)
        }

    @Test
    fun `updating contact info for a missing user maps to not found`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            userService.updateContactInfoResult = AppResult.Error(ContactInfoError.USER_NOT_FOUND)
            application { installAuthRoutesTestApp(userService) }

            val response =
                patchJson(AuthPaths.CONTACT_INFO, REQUEST_BODY) {
                    bearerAuth(testAccessTokenFor(userId = 7))
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }

            assertEquals(HttpStatusCode.NotFound, response.status)
            assertEquals("USER_NOT_FOUND", response.errorBody().code)
        }

    @Test
    fun `updating contact info enforces If-Match and maps stale versions to 412`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }
            val token = testAccessTokenFor(userId = 7)

            val missing = patchJson(AuthPaths.CONTACT_INFO, REQUEST_BODY) { bearerAuth(token) }
            assertEquals(HttpStatusCode.PreconditionRequired, missing.status)
            assertEquals("PRECONDITION_REQUIRED", missing.errorBody().code)
            assertNull(userService.lastUpdateContactInfoCall)

            val weak =
                patchJson(AuthPaths.CONTACT_INFO, REQUEST_BODY) {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "W/\"v1\"")
                }
            assertEquals(HttpStatusCode.PreconditionFailed, weak.status)
            assertEquals("PRECONDITION_FAILED", weak.errorBody().code)
            assertNull(userService.lastUpdateContactInfoCall)

            userService.updateContactInfoResult = AppResult.Error(ContactInfoError.PRECONDITION_FAILED)
            val stale =
                patchJson(AuthPaths.CONTACT_INFO, REQUEST_BODY) {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }
            assertEquals(HttpStatusCode.PreconditionFailed, stale.status)
            assertEquals("PRECONDITION_FAILED", stale.errorBody().code)
        }

    @Test
    fun `unverified user is rejected with 403 EMAIL_NOT_VERIFIED when updating contact info`() =
        testApplication {
            configureTestEnvironment()
            val userService = FakeUserService()
            application {
                installAuthRoutesTestApp(
                    userService = userService,
                    isUserEmailVerified = { false },
                )
            }

            val response =
                patchJson(AuthPaths.CONTACT_INFO, REQUEST_BODY) {
                    bearerAuth(testAccessTokenFor(userId = 7))
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("EMAIL_NOT_VERIFIED", response.errorBody().code)
            assertNull(userService.lastUpdateContactInfoCall)
        }
}
