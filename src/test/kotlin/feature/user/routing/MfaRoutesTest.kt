/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.security.TotpGeneratorVerifier
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.security.PasswordPolicy
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.feature.user.domain.TotpMfaService
import com.mozgobolt.feature.user.domain.model.MfaError
import com.mozgobolt.feature.user.domain.model.SecondFactorVerificationResult
import com.mozgobolt.feature.user.domain.model.TotpConfirmResult
import com.mozgobolt.feature.user.domain.model.TotpSetupResult
import com.mozgobolt.feature.user.routing.dto.response.TotpConfirmResponseDto
import com.mozgobolt.feature.user.routing.dto.response.TotpSetupResponseDto
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val MFA_SETUP_PATH = "/api/v1/auth/mfa/totp/setup"
private const val MFA_CONFIRM_PATH = "/api/v1/auth/mfa/totp/confirm"
private const val MFA_DISABLE_PATH = "/api/v1/auth/mfa/totp/disable"

class MfaRoutesTest {
    private val secureRandom = SecureRandom()
    private val totp = TotpGeneratorVerifier(secureRandom)

    private fun newPassword(): String = "Pass-${UUID.randomUUID()}"

    private fun newTotpCode(): String = totp.generateCode(totp.generateSecret(), Instant.now())

    @Test
    fun `setup returns 200 with secret and otpauthUri and forwards currentPassword`() =
        testApplication {
            configureTestEnvironment()
            val mfaService = FakeTotpMfaService()
            val secret = totp.generateSecret()
            val otpauthUri = totp.buildOtpAuthUri("MozgoBolt", "owner@example.test", secret)
            mfaService.setupResult = AppResult.Success(TotpSetupResult(secret = secret, otpauthUri = otpauthUri))
            application { installMfaRoutesTestApp(mfaService) }
            val password = newPassword()

            val response =
                postJson(MFA_SETUP_PATH, """{"currentPassword":"$password"}""") {
                    bearerAuth(testAccessTokenFor(userId = 11L, role = "BUYER"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.decodeFromString<TotpSetupResponseDto>(response.bodyAsText())
            assertEquals(secret, body.secret)
            assertEquals(otpauthUri, body.otpauthUri)
            assertEquals(
                listOf(FakeTotpMfaService.SetupCall(userId = 11L, currentPassword = password)),
                mfaService.setupCalls,
            )
        }

    @Test
    fun `setup validates currentPassword before calling service`() =
        testApplication {
            configureTestEnvironment()
            val mfaService = FakeTotpMfaService()
            application { installMfaRoutesTestApp(mfaService) }
            val token = testAccessTokenFor(userId = 11L)
            val tooLong = "a".repeat(PasswordPolicy.MAX_LENGTH + 1)

            val emptyResponse =
                postJson(MFA_SETUP_PATH, """{"currentPassword":""}""") {
                    bearerAuth(token)
                }
            val longResponse =
                postJson(MFA_SETUP_PATH, """{"currentPassword":"$tooLong"}""") {
                    bearerAuth(token)
                }

            assertEquals(HttpStatusCode.BadRequest, emptyResponse.status)
            assertEquals(HttpStatusCode.BadRequest, longResponse.status)
            assertTrue(mfaService.setupCalls.isEmpty())
        }

    @Test
    fun `setup maps MfaError to RFC 9457 status codes`() =
        testApplication {
            configureTestEnvironment()
            val mfaService = FakeTotpMfaService()
            application { installMfaRoutesTestApp(mfaService) }
            val token = testAccessTokenFor(userId = 11L)
            val cases =
                listOf(
                    MfaError.INVALID_CREDENTIALS to HttpStatusCode.Unauthorized,
                    MfaError.ACCOUNT_LOCKED to HttpStatusCode.TooManyRequests,
                    MfaError.MFA_ALREADY_ENABLED to HttpStatusCode.Conflict,
                )

            for ((error, expectedStatus) in cases) {
                mfaService.setupResult = AppResult.Error(error)
                val response =
                    postJson(MFA_SETUP_PATH, """{"currentPassword":"${newPassword()}"}""") {
                        bearerAuth(token)
                    }
                assertEquals(expectedStatus, response.status)
                assertEquals(error.name, response.errorBody().code)
            }
        }

    @Test
    fun `confirm returns 200 with recovery codes and forwards totpCode`() =
        testApplication {
            configureTestEnvironment()
            val mfaService = FakeTotpMfaService()
            val recoveryCodes = totp.generateRecoveryCodes()
            mfaService.confirmResult = AppResult.Success(TotpConfirmResult(recoveryCodes))
            application { installMfaRoutesTestApp(mfaService) }
            val code = newTotpCode()

            val response =
                postJson(MFA_CONFIRM_PATH, """{"totpCode":"$code"}""") {
                    bearerAuth(testAccessTokenFor(userId = 15L, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.decodeFromString<TotpConfirmResponseDto>(response.bodyAsText())
            assertEquals(recoveryCodes, body.recoveryCodes)
            assertEquals(
                listOf(FakeTotpMfaService.ConfirmCall(userId = 15L, totpCode = code)),
                mfaService.confirmCalls,
            )
        }

    @Test
    fun `confirm rejects blank and malformed totpCode with 400`() =
        testApplication {
            configureTestEnvironment()
            val mfaService = FakeTotpMfaService()
            application { installMfaRoutesTestApp(mfaService) }
            val token = testAccessTokenFor(userId = 15L)

            for (badCode in listOf("", "   ", "12345", "1234567", "12a456")) {
                val response =
                    postJson(MFA_CONFIRM_PATH, """{"totpCode":"$badCode"}""") {
                        bearerAuth(token)
                    }
                assertEquals(HttpStatusCode.BadRequest, response.status, "Expected 400 for '$badCode'")
            }
            assertTrue(mfaService.confirmCalls.isEmpty())
        }

    @Test
    fun `confirm maps MfaError to expected RFC 9457 status codes`() =
        testApplication {
            configureTestEnvironment()
            val mfaService = FakeTotpMfaService()
            application { installMfaRoutesTestApp(mfaService) }
            val token = testAccessTokenFor(userId = 15L)
            val cases =
                listOf(
                    MfaError.INVALID_MFA_CODE to HttpStatusCode.Unauthorized,
                    MfaError.MFA_SETUP_NOT_STARTED to HttpStatusCode.Conflict,
                    MfaError.MFA_ALREADY_ENABLED to HttpStatusCode.Conflict,
                )

            for ((error, expectedStatus) in cases) {
                mfaService.confirmResult = AppResult.Error(error)
                val response =
                    postJson(MFA_CONFIRM_PATH, """{"totpCode":"${newTotpCode()}"}""") {
                        bearerAuth(token)
                    }
                assertEquals(expectedStatus, response.status)
                assertEquals(error.name, response.errorBody().code)
            }
        }

    @Test
    fun `disable returns 204 with totpCode or recoveryCode`() =
        testApplication {
            configureTestEnvironment()
            val mfaService = FakeTotpMfaService()
            application { installMfaRoutesTestApp(mfaService) }
            val token = testAccessTokenFor(userId = 21L)
            val password = newPassword()
            val totpCode = newTotpCode()
            val recoveryCode = totp.generateRecoveryCodes().first()

            val totpResponse =
                postJson(
                    MFA_DISABLE_PATH,
                    """{"currentPassword":"$password","totpCode":"$totpCode"}""",
                ) {
                    bearerAuth(token)
                }
            val recoveryResponse =
                postJson(
                    MFA_DISABLE_PATH,
                    """{"currentPassword":"$password","recoveryCode":"$recoveryCode"}""",
                ) {
                    bearerAuth(token)
                }

            assertEquals(HttpStatusCode.NoContent, totpResponse.status)
            assertEquals(HttpStatusCode.NoContent, recoveryResponse.status)
            assertEquals(
                listOf(
                    FakeTotpMfaService.DisableCall(21L, password, totpCode, null),
                    FakeTotpMfaService.DisableCall(21L, password, null, recoveryCode),
                ),
                mfaService.disableCalls,
            )
        }

    @Test
    fun `disable validates password and exclusive second-factor fields before calling service`() =
        testApplication {
            configureTestEnvironment()
            val mfaService = FakeTotpMfaService()
            application { installMfaRoutesTestApp(mfaService) }
            val token = testAccessTokenFor(userId = 21L)
            val password = newPassword()
            val totpCode = newTotpCode()
            val recoveryCode = totp.generateRecoveryCodes().first()
            val invalidBodies =
                listOf(
                    """{"currentPassword":"","totpCode":"$totpCode"}""",
                    """{"currentPassword":"$password"}""",
                    """{"currentPassword":"$password","totpCode":"   ","recoveryCode":""}""",
                    """{"currentPassword":"$password","totpCode":"$totpCode","recoveryCode":"$recoveryCode"}""",
                    """{"currentPassword":"$password","totpCode":"123"}""",
                    """{"currentPassword":"$password","recoveryCode":"---"}""",
                    """{"currentPassword":"$password","recoveryCode":"${"A".repeat(33)}"}""",
                )

            for (body in invalidBodies) {
                testApplication {
                    configureTestEnvironment()
                    application { installMfaRoutesTestApp(mfaService) }
                    val response =
                        postJson(MFA_DISABLE_PATH, body) {
                            bearerAuth(token)
                        }
                    assertEquals(HttpStatusCode.BadRequest, response.status, "Expected 400 for body: $body")
                }
            }
            assertTrue(mfaService.disableCalls.isEmpty())
        }

    @Test
    fun `disable maps MfaError to expected RFC 9457 status codes`() =
        testApplication {
            configureTestEnvironment()
            val mfaService = FakeTotpMfaService()
            application { installMfaRoutesTestApp(mfaService) }
            val token = testAccessTokenFor(userId = 21L)
            val cases =
                listOf(
                    MfaError.INVALID_CREDENTIALS to HttpStatusCode.Unauthorized,
                    MfaError.INVALID_MFA_CODE to HttpStatusCode.Unauthorized,
                    MfaError.ACCOUNT_LOCKED to HttpStatusCode.TooManyRequests,
                    MfaError.MFA_NOT_ENABLED to HttpStatusCode.Conflict,
                )

            for ((error, expectedStatus) in cases) {
                mfaService.disableResult = AppResult.Error(error)
                val response =
                    postJson(
                        MFA_DISABLE_PATH,
                        """{"currentPassword":"${newPassword()}","totpCode":"${newTotpCode()}"}""",
                    ) {
                        bearerAuth(token)
                    }
                assertEquals(expectedStatus, response.status)
                assertEquals(error.name, response.errorBody().code)
            }
        }

    @Test
    fun `unauthenticated requests and unknown roles are rejected on all MFA endpoints`() =
        testApplication {
            configureTestEnvironment()
            val mfaService = FakeTotpMfaService()
            application { installMfaRoutesTestApp(mfaService) }
            val unknownRoleToken = testAccessTokenFor(userId = 99L, role = "ADMIN")

            val unauthSetup = client.post(MFA_SETUP_PATH)
            val unauthConfirm = client.post(MFA_CONFIRM_PATH)
            val unauthDisable = client.post(MFA_DISABLE_PATH)
            val forbiddenSetup =
                postJson(MFA_SETUP_PATH, """{"currentPassword":"${newPassword()}"}""") {
                    bearerAuth(unknownRoleToken)
                }

            assertEquals(HttpStatusCode.Unauthorized, unauthSetup.status)
            assertEquals(HttpStatusCode.Unauthorized, unauthConfirm.status)
            assertEquals(HttpStatusCode.Unauthorized, unauthDisable.status)
            assertEquals(HttpStatusCode.Forbidden, forbiddenSetup.status)
            assertEquals("FORBIDDEN", forbiddenSetup.errorBody().code)
            assertTrue(mfaService.setupCalls.isEmpty())
            assertTrue(mfaService.confirmCalls.isEmpty())
            assertTrue(mfaService.disableCalls.isEmpty())
        }

    @Test
    fun `mfa endpoints enforce AUTH_LIMIT of 5 requests per minute`() =
        testApplication {
            configureTestEnvironment()
            val mfaService = FakeTotpMfaService()
            mfaService.confirmResult = AppResult.Error(MfaError.INVALID_MFA_CODE)
            application { installMfaRoutesTestApp(mfaService) }
            val token = testAccessTokenFor(userId = 31L)

            val statuses =
                (1..6).map {
                    postJson(MFA_CONFIRM_PATH, """{"totpCode":"${newTotpCode()}"}""") {
                        bearerAuth(token)
                    }.status
                }

            assertEquals(List(5) { HttpStatusCode.Unauthorized }, statuses.take(5))
            assertEquals(HttpStatusCode.TooManyRequests, statuses.last())
            assertEquals(5, mfaService.confirmCalls.size)
        }
}

private fun Application.installMfaRoutesTestApp(mfaService: TotpMfaService) {
    installTestModules()
    routing {
        apiV1 {
            mfaRoutes(mfaService)
        }
    }
}

private class FakeTotpMfaService : TotpMfaService {
    data class SetupCall(
        val userId: Long,
        val currentPassword: String,
    )

    data class ConfirmCall(
        val userId: Long,
        val totpCode: String,
    )

    data class DisableCall(
        val userId: Long,
        val currentPassword: String,
        val totpCode: String?,
        val recoveryCode: String?,
    )

    val setupCalls = mutableListOf<SetupCall>()
    val confirmCalls = mutableListOf<ConfirmCall>()
    val disableCalls = mutableListOf<DisableCall>()

    var setupResult: AppResult<TotpSetupResult, MfaError> =
        AppResult.Success(
            TotpSetupResult(
                secret = TotpGeneratorVerifier(SecureRandom()).generateSecret(),
                otpauthUri = "otpauth://totp/MozgoBolt:test",
            ),
        )
    var confirmResult: AppResult<TotpConfirmResult, MfaError> =
        AppResult.Success(TotpConfirmResult(TotpGeneratorVerifier(SecureRandom()).generateRecoveryCodes(count = 1)))
    var disableResult: AppResult<Unit, MfaError> = AppResult.Success(Unit)

    override suspend fun setupTotp(
        userId: Long,
        currentPassword: String,
    ): AppResult<TotpSetupResult, MfaError> {
        setupCalls += SetupCall(userId, currentPassword)
        return setupResult
    }

    override suspend fun confirmTotp(
        userId: Long,
        totpCode: String,
    ): AppResult<TotpConfirmResult, MfaError> {
        confirmCalls += ConfirmCall(userId, totpCode)
        return confirmResult
    }

    override suspend fun disableTotp(
        userId: Long,
        currentPassword: String,
        totpCode: String?,
        recoveryCode: String?,
    ): AppResult<Unit, MfaError> {
        disableCalls += DisableCall(userId, currentPassword, totpCode, recoveryCode)
        return disableResult
    }

    override suspend fun verifySecondFactorInActiveTx(
        userId: Long,
        totpCode: String?,
        recoveryCode: String?,
        databaseNow: Instant,
    ): SecondFactorVerificationResult = SecondFactorVerificationResult.NotRequired
}
