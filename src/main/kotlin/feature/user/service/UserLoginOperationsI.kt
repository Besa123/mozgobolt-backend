/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.audit.SecurityAuditEntry
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditLog
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.core.domain.validation.EmailValidator
import com.mozgobolt.feature.user.domain.TotpMfaService
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.model.AuthResponse
import com.mozgobolt.feature.user.domain.model.LockoutPolicy
import com.mozgobolt.feature.user.domain.model.LoginError
import com.mozgobolt.feature.user.domain.model.SecondFactorVerificationResult
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.isLockedAt
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.util.UUID

private val logger = KotlinLogging.logger {}

private data class ReservedLoginAttempt(
    val userId: Long,
    val passwordHash: String,
    val reservedAttempts: Int,
    val reservedLockedUntil: Instant?,
)

private sealed interface LoginReservation {
    data class Reserved(
        val attempt: ReservedLoginAttempt,
    ) : LoginReservation

    data object MissingUser : LoginReservation

    data class AlreadyLocked(
        val userId: Long,
    ) : LoginReservation
}

private data class LoginRequestContext(
    val totpCode: String? = null,
    val recoveryCode: String? = null,
    val dpopJkt: String? = null,
    val userAgentSummary: String? = null,
)

internal class UserLoginOperationsI(
    private val userRepository: UserRepository,
    private val passwordService: PasswordService,
    private val tokenManager: TokenManager,
    private val emailValidator: EmailValidator,
    private val tx: TransactionalRunner,
    private val auditLog: SecurityAuditLog? = null,
    private val totpMfaService: TotpMfaService? = null,
) {
    private val dummyPasswordHashMutex = Mutex()

    @Volatile
    private var cachedDummyPasswordHash: String? = null

    suspend fun warmUpDummyPasswordHash() {
        dummyPasswordHash()
    }

    suspend fun signInUser(
        password: String,
        email: String,
        totpCode: String? = null,
        recoveryCode: String? = null,
        dpopJkt: String? = null,
        userAgentSummary: String? = null,
    ): AppResult<AuthResponse, LoginError> {
        val normalizedEmail = emailValidator.normalize(email)
        val loginContext =
            LoginRequestContext(
                totpCode = totpCode,
                recoveryCode = recoveryCode,
                dpopJkt = dpopJkt,
                userAgentSummary = userAgentSummary,
            )
        return when (val reservation = reserveLoginAttempt(normalizedEmail)) {
            LoginReservation.MissingUser -> {
                verifyDummyPassword(password)
                AppResult.Error(LoginError.INVALID_CREDENTIALS)
            }

            is LoginReservation.AlreadyLocked -> {
                verifyDummyPassword(password)
                recordLoginFailure(userId = reservation.userId, reasonCode = "ACCOUNT_LOCKED")
                logger.warn { "Login attempt on locked account: ${reservation.userId}" }
                AppResult.Error(LoginError.ACCOUNT_LOCKED)
            }

            is LoginReservation.Reserved -> {
                verifyReservedAttempt(password, reservation.attempt, loginContext)
            }
        }
    }

    private suspend fun reserveLoginAttempt(normalizedEmail: String): LoginReservation =
        tx.transactional {
            val user =
                userRepository.findUserByEmailForUpdate(normalizedEmail)
                    ?: return@transactional LoginReservation.MissingUser
            val databaseNow = userRepository.currentDatabaseTime()
            if (user.isLockedAt(databaseNow)) {
                return@transactional LoginReservation.AlreadyLocked(user.id)
            }

            val nextAttempts = user.failedLoginAttempts + 1
            val nextLockedUntil = LockoutPolicy.calculateLockUntil(nextAttempts, databaseNow)
            userRepository.updateLoginFailureState(
                userId = user.id,
                failedAttempts = nextAttempts,
                lockedUntil = nextLockedUntil,
            )
            LoginReservation.Reserved(
                ReservedLoginAttempt(
                    userId = user.id,
                    passwordHash = user.passwordHash,
                    reservedAttempts = nextAttempts,
                    reservedLockedUntil = nextLockedUntil,
                ),
            )
        }

    private suspend fun verifyReservedAttempt(
        password: String,
        reserved: ReservedLoginAttempt,
        loginContext: LoginRequestContext,
    ): AppResult<AuthResponse, LoginError> {
        if (passwordService.verifyPassword(password = password, hash = reserved.passwordHash)) {
            return completeSuccessfulSignIn(reserved, loginContext)
        }

        if (reserved.reservedLockedUntil != null) {
            recordLoginFailure(userId = reserved.userId, reasonCode = "ACCOUNT_LOCKED")
            logger.warn {
                "Account ${reserved.userId} locked until ${reserved.reservedLockedUntil} " +
                    "after ${reserved.reservedAttempts} failed attempts"
            }
            return AppResult.Error(LoginError.ACCOUNT_LOCKED)
        }

        recordLoginFailure(userId = reserved.userId, reasonCode = "INVALID_CREDENTIALS")
        return AppResult.Error(LoginError.INVALID_CREDENTIALS)
    }

    private suspend fun recordLoginFailure(
        userId: Long,
        reasonCode: String,
    ) {
        val log = auditLog ?: return
        tx.transactional {
            log.appendInCurrentTransaction(
                SecurityAuditEntry(
                    occurredAt = userRepository.currentDatabaseTime(),
                    eventType = SecurityAuditEventType.LOGIN_FAILED,
                    outcome = SecurityAuditOutcome.FAILED,
                    actorUserId = userId,
                    targetType = "USER",
                    targetId = userId.toString(),
                    reasonCode = reasonCode,
                ),
            )
        }
    }

    private suspend fun verifyDummyPassword(password: String) {
        passwordService.verifyPassword(password = password, hash = dummyPasswordHash())
    }

    private suspend fun dummyPasswordHash(): String {
        cachedDummyPasswordHash?.let { return it }
        return dummyPasswordHashMutex.withLock {
            cachedDummyPasswordHash
                ?: passwordService
                    .hashPassword(UUID.randomUUID().toString())
                    .also { cachedDummyPasswordHash = it }
        }
    }

    private suspend fun completeSuccessfulSignIn(
        reserved: ReservedLoginAttempt,
        loginContext: LoginRequestContext,
    ): AppResult<AuthResponse, LoginError> =
        tx.transactional {
            val currentUser =
                userRepository.findUserByIdForUpdate(reserved.userId)
                    ?: return@transactional AppResult.Error(LoginError.INVALID_CREDENTIALS)
            val databaseNow = userRepository.currentDatabaseTime()
            if (currentUser.passwordHash != reserved.passwordHash) {
                return@transactional AppResult.Error(LoginError.INVALID_CREDENTIALS)
            }
            val isLockedConcurrently =
                currentUser.isLockedAt(databaseNow) && currentUser.lockedUntil != reserved.reservedLockedUntil
            if (isLockedConcurrently) {
                logger.warn { "Login attempt on locked account: ${currentUser.id}" }
                return@transactional AppResult.Error(LoginError.ACCOUNT_LOCKED)
            }

            verifyMfaForLogin(currentUser, loginContext, databaseNow)?.let { mfaError ->
                return@transactional AppResult.Error(mfaError)
            }

            if (currentUser.failedLoginAttempts > 0 || currentUser.lockedUntil != null) {
                userRepository.resetFailedLogins(currentUser.id)
            }

            issueSessionTokens(currentUser, databaseNow, loginContext)
        }

    private suspend fun verifyMfaForLogin(
        currentUser: User,
        loginContext: LoginRequestContext,
        databaseNow: Instant,
    ): LoginError? {
        val mfaService = totpMfaService ?: return null
        val outcome =
            mfaService.verifySecondFactorInActiveTx(
                userId = currentUser.id,
                totpCode = loginContext.totpCode,
                recoveryCode = loginContext.recoveryCode,
                databaseNow = databaseNow,
            )
        return when (outcome) {
            SecondFactorVerificationResult.NotRequired,
            SecondFactorVerificationResult.VerifiedTotp,
            -> {
                null
            }

            SecondFactorVerificationResult.VerifiedRecoveryCode -> {
                auditLog?.appendInCurrentTransaction(
                    SecurityAuditEntry(
                        occurredAt = databaseNow,
                        eventType = SecurityAuditEventType.MFA_RECOVERY_CODE_USED,
                        outcome = SecurityAuditOutcome.SUCCEEDED,
                        actorUserId = currentUser.id,
                        actorRole = currentUser.role.name,
                        targetType = "USER",
                        targetId = currentUser.id.toString(),
                    ),
                )
                null
            }

            SecondFactorVerificationResult.MfaRequired -> {
                LoginError.MFA_REQUIRED
            }

            SecondFactorVerificationResult.InvalidCode -> {
                auditLog?.appendInCurrentTransaction(
                    SecurityAuditEntry(
                        occurredAt = databaseNow,
                        eventType = SecurityAuditEventType.MFA_VERIFICATION_FAILED,
                        outcome = SecurityAuditOutcome.FAILED,
                        actorUserId = currentUser.id,
                        actorRole = currentUser.role.name,
                        targetType = "USER",
                        targetId = currentUser.id.toString(),
                        reasonCode = LoginError.INVALID_MFA_CODE.name,
                    ),
                )
                LoginError.INVALID_MFA_CODE
            }
        }
    }

    private suspend fun issueSessionTokens(
        currentUser: User,
        issuedAt: Instant,
        loginContext: LoginRequestContext,
    ): AppResult.Success<AuthResponse> {
        val familyId = UUID.randomUUID().toString()
        val refreshToken =
            tokenManager.generateRefreshToken(
                userId = currentUser.id,
                issuedAt = issuedAt,
            )
        userRepository.saveRefreshToken(
            userId = currentUser.id,
            token = tokenManager.hashTokenForStorage(refreshToken.token),
            familyId = familyId,
            tokenExpiresAt = refreshToken.expiresAt,
            familyExpiresAt = refreshToken.expiresAt,
            dpopJkt = loginContext.dpopJkt,
            userAgentSummary = loginContext.userAgentSummary,
            lastUsedAt = issuedAt,
        )
        val accessToken =
            tokenManager.generateAccessToken(
                userId = currentUser.id,
                role = currentUser.role.name,
                familyId = familyId,
                issuedAt = issuedAt,
                dpopJkt = loginContext.dpopJkt,
            )
        auditLog?.appendInCurrentTransaction(
            SecurityAuditEntry(
                occurredAt = issuedAt,
                eventType = SecurityAuditEventType.LOGIN_SUCCEEDED,
                outcome = SecurityAuditOutcome.SUCCEEDED,
                actorUserId = currentUser.id,
                actorRole = currentUser.role.name,
                sessionId = familyId,
                targetType = "USER",
                targetId = currentUser.id.toString(),
            ),
        )
        return AppResult.Success(AuthResponse(accessToken = accessToken, refreshToken = refreshToken.token))
    }
}
