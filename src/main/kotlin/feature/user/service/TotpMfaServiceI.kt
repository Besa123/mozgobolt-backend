/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.data.security.TotpGeneratorVerifier
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditLog
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.core.domain.security.TotpSecretCipher
import com.mozgobolt.feature.user.domain.TotpMfaService
import com.mozgobolt.feature.user.domain.UserMfaRepository
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.model.MfaError
import com.mozgobolt.feature.user.domain.model.SecondFactorVerificationResult
import com.mozgobolt.feature.user.domain.model.TotpConfirmResult
import com.mozgobolt.feature.user.domain.model.TotpSetupResult
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.UserMfaRecord
import com.mozgobolt.feature.user.domain.model.UserRole
import java.time.Instant

private const val TOTP_ISSUER = "MozgoBolt"
private const val REASON_RECOVERY_CODE = "RECOVERY_CODE"
private const val REASON_TOTP = "TOTP"
private const val RECOVERY_HASH_PREFIX = "mfa-recovery"

private sealed interface ChallengeVerificationMode {
    data object LoginStepUp : ChallengeVerificationMode

    data class DisableMfa(
        val actorRole: UserRole,
    ) : ChallengeVerificationMode
}

private sealed interface SecondFactorInput {
    data object Missing : SecondFactorInput

    data object Ambiguous : SecondFactorInput

    data class Totp(
        val code: String,
    ) : SecondFactorInput

    data class Recovery(
        val code: String,
    ) : SecondFactorInput

    companion object {
        fun parse(
            totpCode: String?,
            recoveryCode: String?,
        ): SecondFactorInput {
            val cleanTotp = totpCode?.run { trim().takeIf(String::isNotEmpty) }
            val cleanRecovery = recoveryCode?.run { trim().takeIf(String::isNotEmpty) }
            return when {
                cleanTotp == null && cleanRecovery == null -> Missing
                cleanTotp != null && cleanRecovery != null -> Ambiguous
                cleanTotp != null -> Totp(cleanTotp)
                cleanRecovery != null -> Recovery(cleanRecovery)
                else -> Missing
            }
        }
    }
}

class TotpMfaServiceI(
    private val userRepository: UserRepository,
    private val userMfaRepository: UserMfaRepository,
    passwordService: PasswordService,
    private val tokenManager: TokenManager,
    private val totpSecretCipher: TotpSecretCipher,
    private val tx: TransactionalRunner,
    private val auditLog: SecurityAuditLog,
    private val totpGeneratorVerifier: TotpGeneratorVerifier = TotpGeneratorVerifier(),
) : TotpMfaService {
    private val passwordGate =
        MfaPasswordVerificationGate(
            userRepository = userRepository,
            passwordService = passwordService,
            tx = tx,
            auditLog = auditLog,
        )

    override suspend fun setupTotp(
        userId: Long,
        currentPassword: String,
    ): AppResult<TotpSetupResult, MfaError> =
        passwordGate.runWithVerifiedPassword(
            userId = userId,
            currentPassword = currentPassword,
            eventType = SecurityAuditEventType.MFA_SETUP_STARTED,
        ) { currentUser ->
            completeTotpSetupInTx(currentUser)
        }

    override suspend fun confirmTotp(
        userId: Long,
        totpCode: String,
    ): AppResult<TotpConfirmResult, MfaError> =
        tx.transactional {
            val currentUser =
                userRepository.findUserByIdForUpdate(userId)
                    ?: return@transactional AppResult.Error(MfaError.INVALID_CREDENTIALS)
            val mfaRecord =
                userMfaRepository.findMfaRecord(userId)
                    ?: return@transactional AppResult.Error(MfaError.INVALID_CREDENTIALS)
            if (mfaRecord.isTotpEnabled) {
                return@transactional AppResult.Error(MfaError.MFA_ALREADY_ENABLED)
            }
            val pendingEncrypted =
                mfaRecord.totpPendingSecretEncrypted
                    ?: return@transactional AppResult.Error(MfaError.MFA_SETUP_NOT_STARTED)

            val pendingSecret = totpSecretCipher.decrypt(userId = userId, ciphertext = pendingEncrypted)
            val databaseNow = userRepository.currentDatabaseTime()
            val matchedStep =
                totpGeneratorVerifier.verifyCode(
                    base32Secret = pendingSecret,
                    code = totpCode.trim(),
                    now = databaseNow,
                    lastUsedStep = null,
                )
            if (matchedStep == null || matchedStep < 0L) {
                auditLog.appendMfaVerificationFailed(
                    occurredAt = databaseNow,
                    userId = userId,
                    actorRole = currentUser.role,
                )
                return@transactional AppResult.Error(MfaError.INVALID_MFA_CODE)
            }

            activateConfirmedTotpInTx(
                user = currentUser,
                plaintextSecret = pendingSecret,
                matchedStep = matchedStep,
                databaseNow = databaseNow,
            )
        }

    override suspend fun disableTotp(
        userId: Long,
        currentPassword: String,
        totpCode: String?,
        recoveryCode: String?,
    ): AppResult<Unit, MfaError> =
        passwordGate.runWithVerifiedPassword(
            userId = userId,
            currentPassword = currentPassword,
            eventType = SecurityAuditEventType.MFA_DISABLED,
        ) { currentUser ->
            completeTotpDisableInTx(
                user = currentUser,
                totpCode = totpCode,
                recoveryCode = recoveryCode,
            )
        }

    override suspend fun verifySecondFactorInActiveTx(
        userId: Long,
        totpCode: String?,
        recoveryCode: String?,
        databaseNow: Instant,
    ): SecondFactorVerificationResult {
        val mfaRecord = userMfaRepository.findMfaRecord(userId)
        if (mfaRecord == null || !mfaRecord.isTotpEnabled) {
            return SecondFactorVerificationResult.NotRequired
        }
        return verifyChallengeForEnabledMfa(
            userId = userId,
            mfaRecord = mfaRecord,
            input = SecondFactorInput.parse(totpCode = totpCode, recoveryCode = recoveryCode),
            databaseNow = databaseNow,
            mode = ChallengeVerificationMode.LoginStepUp,
        )
    }

    private suspend fun completeTotpSetupInTx(user: User): AppResult<TotpSetupResult, MfaError> {
        resetFailedLoginsIfNeeded(user)
        val mfaRecord =
            userMfaRepository.findMfaRecord(user.id)
                ?: return AppResult.Error(MfaError.INVALID_CREDENTIALS)
        if (mfaRecord.isTotpEnabled) {
            return AppResult.Error(MfaError.MFA_ALREADY_ENABLED)
        }

        val secret = totpGeneratorVerifier.generateSecret()
        val encryptedSecret = totpSecretCipher.encrypt(userId = user.id, plaintextSecret = secret)
        userMfaRepository.stagePendingTotpSecret(userId = user.id, encryptedSecret = encryptedSecret)
        val otpauthUri =
            totpGeneratorVerifier.buildOtpAuthUri(
                issuer = TOTP_ISSUER,
                accountLabel = user.email,
                base32Secret = secret,
            )
        auditLog.appendMfaAudit(
            occurredAt = userRepository.currentDatabaseTime(),
            eventType = SecurityAuditEventType.MFA_SETUP_STARTED,
            outcome = SecurityAuditOutcome.SUCCEEDED,
            userId = user.id,
            actorRole = user.role,
        )
        return AppResult.Success(TotpSetupResult(secret = secret, otpauthUri = otpauthUri))
    }

    private suspend fun activateConfirmedTotpInTx(
        user: User,
        plaintextSecret: String,
        matchedStep: Long,
        databaseNow: Instant,
    ): AppResult<TotpConfirmResult, MfaError> {
        val encryptedSecret = totpSecretCipher.encrypt(userId = user.id, plaintextSecret = plaintextSecret)
        userMfaRepository.activateTotp(
            userId = user.id,
            encryptedSecret = encryptedSecret,
            enabledAt = databaseNow,
            initialStep = matchedStep,
        )
        val recoveryCodes = totpGeneratorVerifier.generateRecoveryCodes()
        val codeHashes =
            recoveryCodes.map { code ->
                val normalized = totpGeneratorVerifier.normalizeRecoveryCode(code)
                tokenManager.hashTokenForStorage(recoveryHashInput(userId = user.id, normalizedCode = normalized))
            }
        userMfaRepository.replaceRecoveryCodes(
            userId = user.id,
            codeHashes = codeHashes,
            createdAt = databaseNow,
        )
        auditLog.appendMfaAudit(
            occurredAt = databaseNow,
            eventType = SecurityAuditEventType.MFA_ENABLED,
            outcome = SecurityAuditOutcome.SUCCEEDED,
            userId = user.id,
            actorRole = user.role,
        )
        return AppResult.Success(TotpConfirmResult(recoveryCodes = recoveryCodes))
    }

    private suspend fun completeTotpDisableInTx(
        user: User,
        totpCode: String?,
        recoveryCode: String?,
    ): AppResult<Unit, MfaError> {
        val mfaRecord =
            userMfaRepository.findMfaRecord(user.id)
                ?: return AppResult.Error(MfaError.INVALID_CREDENTIALS)
        if (!mfaRecord.isTotpEnabled) {
            resetFailedLoginsIfNeeded(user)
            return AppResult.Error(MfaError.MFA_NOT_ENABLED)
        }

        val databaseNow = userRepository.currentDatabaseTime()
        val verification =
            verifyChallengeForEnabledMfa(
                userId = user.id,
                mfaRecord = mfaRecord,
                input = SecondFactorInput.parse(totpCode = totpCode, recoveryCode = recoveryCode),
                databaseNow = databaseNow,
                mode = ChallengeVerificationMode.DisableMfa(actorRole = user.role),
            )
        return when (verification) {
            SecondFactorVerificationResult.VerifiedTotp -> {
                finalizeTotpDisableInTx(user = user, databaseNow = databaseNow, factorReason = REASON_TOTP)
            }

            SecondFactorVerificationResult.VerifiedRecoveryCode -> {
                finalizeTotpDisableInTx(user = user, databaseNow = databaseNow, factorReason = REASON_RECOVERY_CODE)
            }

            SecondFactorVerificationResult.MfaRequired -> {
                auditLog.appendMfaVerificationFailed(occurredAt = databaseNow, userId = user.id, actorRole = user.role)
                AppResult.Error(MfaError.INVALID_MFA_CODE)
            }

            SecondFactorVerificationResult.InvalidCode,
            SecondFactorVerificationResult.NotRequired,
            -> {
                AppResult.Error(MfaError.INVALID_MFA_CODE)
            }
        }
    }

    private suspend fun finalizeTotpDisableInTx(
        user: User,
        databaseNow: Instant,
        factorReason: String,
    ): AppResult<Unit, MfaError> {
        resetFailedLoginsIfNeeded(user)
        userMfaRepository.disableTotp(user.id)
        auditLog.appendMfaAudit(
            occurredAt = databaseNow,
            eventType = SecurityAuditEventType.MFA_DISABLED,
            outcome = SecurityAuditOutcome.SUCCEEDED,
            userId = user.id,
            actorRole = user.role,
            reasonCode = factorReason,
        )
        return AppResult.Success(Unit)
    }

    private suspend fun verifyChallengeForEnabledMfa(
        userId: Long,
        mfaRecord: UserMfaRecord,
        input: SecondFactorInput,
        databaseNow: Instant,
        mode: ChallengeVerificationMode,
    ): SecondFactorVerificationResult =
        when (input) {
            SecondFactorInput.Missing -> {
                SecondFactorVerificationResult.MfaRequired
            }

            SecondFactorInput.Ambiguous -> {
                auditMfaFailureIfNeeded(userId = userId, databaseNow = databaseNow, mode = mode)
                SecondFactorVerificationResult.InvalidCode
            }

            is SecondFactorInput.Totp -> {
                verifyTotpChallenge(
                    userId = userId,
                    mfaRecord = mfaRecord,
                    totpCode = input.code,
                    databaseNow = databaseNow,
                    mode = mode,
                )
            }

            is SecondFactorInput.Recovery -> {
                verifyRecoveryChallenge(
                    userId = userId,
                    rawRecoveryCode = input.code,
                    databaseNow = databaseNow,
                    mode = mode,
                )
            }
        }

    private suspend fun verifyTotpChallenge(
        userId: Long,
        mfaRecord: UserMfaRecord,
        totpCode: String,
        databaseNow: Instant,
        mode: ChallengeVerificationMode,
    ): SecondFactorVerificationResult {
        val encryptedSecret = mfaRecord.totpSecretEncrypted ?: return SecondFactorVerificationResult.NotRequired
        val secret = totpSecretCipher.decrypt(userId = userId, ciphertext = encryptedSecret)
        val matchedStep =
            totpGeneratorVerifier.verifyCode(
                base32Secret = secret,
                code = totpCode,
                now = databaseNow,
                lastUsedStep = mfaRecord.lastUsedTotpStep,
            )
        if (matchedStep == null || matchedStep < 0L) {
            auditMfaFailureIfNeeded(userId = userId, databaseNow = databaseNow, mode = mode)
            return SecondFactorVerificationResult.InvalidCode
        }
        if (mode is ChallengeVerificationMode.LoginStepUp) {
            userMfaRepository.updateLastUsedTotpStep(userId = userId, step = matchedStep)
        }
        return SecondFactorVerificationResult.VerifiedTotp
    }

    private suspend fun verifyRecoveryChallenge(
        userId: Long,
        rawRecoveryCode: String,
        databaseNow: Instant,
        mode: ChallengeVerificationMode,
    ): SecondFactorVerificationResult {
        val normalized = totpGeneratorVerifier.normalizeRecoveryCode(rawRecoveryCode)
        if (normalized.isEmpty()) {
            auditMfaFailureIfNeeded(userId = userId, databaseNow = databaseNow, mode = mode)
            return SecondFactorVerificationResult.InvalidCode
        }
        val candidateHashes =
            tokenManager.candidateTokenHashesForLookup(
                recoveryHashInput(userId = userId, normalizedCode = normalized),
            )
        val wasConsumed =
            userMfaRepository.consumeRecoveryCode(
                userId = userId,
                candidateHashes = candidateHashes,
                usedAt = databaseNow,
            )
        if (!wasConsumed) {
            auditMfaFailureIfNeeded(userId = userId, databaseNow = databaseNow, mode = mode)
            return SecondFactorVerificationResult.InvalidCode
        }
        return SecondFactorVerificationResult.VerifiedRecoveryCode
    }

    private fun auditMfaFailureIfNeeded(
        userId: Long,
        databaseNow: Instant,
        mode: ChallengeVerificationMode,
    ) {
        if (mode is ChallengeVerificationMode.DisableMfa) {
            auditLog.appendMfaVerificationFailed(
                occurredAt = databaseNow,
                userId = userId,
                actorRole = mode.actorRole,
            )
        }
    }

    private suspend fun resetFailedLoginsIfNeeded(user: User) {
        if (user.failedLoginAttempts > 0 || user.lockedUntil != null) {
            userRepository.resetFailedLogins(user.id)
        }
    }
}

private fun recoveryHashInput(
    userId: Long,
    normalizedCode: String,
): String = "$RECOVERY_HASH_PREFIX:$userId:$normalizedCode"
