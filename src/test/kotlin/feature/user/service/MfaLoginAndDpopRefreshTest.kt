/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.data.validator.StandardEmailValidator
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.audit.NoOpSecurityAuditLog
import com.mozgobolt.core.domain.audit.SecurityAuditEntry
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditLog
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.feature.user.domain.TotpMfaService
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.model.LoginError
import com.mozgobolt.feature.user.domain.model.MfaError
import com.mozgobolt.feature.user.domain.model.RefreshError
import com.mozgobolt.feature.user.domain.model.SecondFactorVerificationResult
import com.mozgobolt.feature.user.domain.model.TokenValidationResult
import com.mozgobolt.feature.user.domain.model.TotpConfirmResult
import com.mozgobolt.feature.user.domain.model.TotpSetupResult
import com.mozgobolt.feature.user.domain.model.UserRole
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class MfaLoginAndDpopRefreshTest {
    private class StubTotpMfaService(
        var outcome: SecondFactorVerificationResult,
    ) : TotpMfaService {
        override suspend fun setupTotp(
            userId: Long,
            currentPassword: String,
        ): AppResult<TotpSetupResult, MfaError> = error("unused")

        override suspend fun confirmTotp(
            userId: Long,
            totpCode: String,
        ): AppResult<TotpConfirmResult, MfaError> = error("unused")

        override suspend fun disableTotp(
            userId: Long,
            currentPassword: String,
            totpCode: String?,
            recoveryCode: String?,
        ): AppResult<Unit, MfaError> = error("unused")

        override suspend fun verifySecondFactorInActiveTx(
            userId: Long,
            totpCode: String?,
            recoveryCode: String?,
            databaseNow: Instant,
        ): SecondFactorVerificationResult = outcome
    }

    @Test
    fun `MFA login emits exactly one audit row on failure or recovery code and preserves lockout on missing factor`() =
        runBlocking {
            val password = "Pass-${UUID.randomUUID()}"
            val email = "mfa-${UUID.randomUUID()}@example.invalid"
            val userRepo = FakeUserRepository()
            val passwordService = CountingPasswordService()
            val tokenManager = FakeTokenManager()
            val auditEntries = mutableListOf<SecurityAuditEntry>()
            val auditLog =
                object : SecurityAuditLog {
                    override fun appendInCurrentTransaction(entry: SecurityAuditEntry) {
                        auditEntries += entry
                    }
                }
            val seeded =
                userRepo.seedVerifiedUser(
                    email = email,
                    password = password,
                    role = UserRole.VENDOR,
                )

            val mfaService = StubTotpMfaService(SecondFactorVerificationResult.MfaRequired)
            val loginOps =
                UserLoginOperationsI(
                    userRepository = userRepo,
                    passwordService = passwordService,
                    tokenManager = tokenManager,
                    emailValidator = StandardEmailValidator(),
                    tx = NoopTransactionalRunner(),
                    auditLog = auditLog,
                    totpMfaService = mfaService,
                )

            val missingFactor = loginOps.signInUser(password = password, email = email)
            assertEquals(AppResult.Error(LoginError.MFA_REQUIRED), missingFactor)
            assertEquals(1, userRepo.findUserById(seeded.id)?.failedLoginAttempts)
            assertEquals(0, auditEntries.size)

            mfaService.outcome = SecondFactorVerificationResult.InvalidCode
            val badCode = loginOps.signInUser(password = password, email = email, totpCode = "000000")
            assertEquals(AppResult.Error(LoginError.INVALID_MFA_CODE), badCode)
            assertEquals(1, auditEntries.count { it.eventType == SecurityAuditEventType.MFA_VERIFICATION_FAILED })
            assertEquals(SecurityAuditOutcome.FAILED, auditEntries.single().outcome)
            assertEquals(UserRole.VENDOR.name, auditEntries.single().actorRole)

            auditEntries.clear()
            mfaService.outcome = SecondFactorVerificationResult.VerifiedRecoveryCode
            val recoveryLogin = loginOps.signInUser(password = password, email = email, recoveryCode = "AAAA-BBBB")
            assertIs<AppResult.Success<*>>(recoveryLogin)
            assertEquals(0, userRepo.findUserById(seeded.id)?.failedLoginAttempts)
            assertEquals(1, auditEntries.count { it.eventType == SecurityAuditEventType.MFA_RECOVERY_CODE_USED })
            assertEquals(1, auditEntries.count { it.eventType == SecurityAuditEventType.LOGIN_SUCCEEDED })
        }

    @Test
    fun `refreshToken returns INVALID_DPOP_PROOF without revoking family on DpopMismatch`() =
        runBlocking {
            val delegate = FakeUserRepository()
            var revokedFamilies = 0
            val userRepo =
                object : UserRepository by delegate {
                    override suspend fun validateAndRevokeRefreshToken(
                        userId: Long,
                        candidateTokenHashes: List<String>,
                        callerDpopJkt: String?,
                    ): TokenValidationResult = TokenValidationResult.DpopMismatch

                    override suspend fun revokeTokenFamily(familyId: String) {
                        revokedFamilies++
                        delegate.revokeTokenFamily(familyId)
                    }
                }
            val tokenManager = FakeTokenManager()
            val user =
                delegate.seedVerifiedUser(
                    email = "dpop-${UUID.randomUUID()}@example.invalid",
                    password = "Pass-${UUID.randomUUID()}",
                    role = UserRole.BUYER,
                )
            val generated = tokenManager.generateRefreshToken(userId = user.id, issuedAt = Instant.now())
            val refreshOps =
                UserRefreshTokenOperations(
                    userRepository = userRepo,
                    tokenManager = tokenManager,
                    tx = NoopTransactionalRunner(),
                    revocationBus = SessionRevocationBus(),
                    auditLog = NoOpSecurityAuditLog,
                    vehicleAssignmentSessionTerminator = FakeVehicleAssignmentSessionTerminator(),
                )

            val result =
                refreshOps.refreshToken(
                    oldRefreshToken = generated.token,
                    dpopJkt = null,
                    userAgentSummary = "Chrome on macOS",
                )
            assertEquals(AppResult.Error(RefreshError.INVALID_DPOP_PROOF), result)
            assertEquals(0, revokedFamilies)
        }
}
