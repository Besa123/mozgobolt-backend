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
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.model.LockoutPolicy
import com.mozgobolt.feature.user.domain.model.MfaError
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.domain.model.isLockedAt
import java.time.Instant

private const val TARGET_TYPE_USER = "USER"
private const val REASON_ACCOUNT_LOCKED = "ACCOUNT_LOCKED"

private sealed interface PasswordAttemptReservation {
    data object MissingUser : PasswordAttemptReservation

    data object AlreadyLocked : PasswordAttemptReservation

    data class Reserved(
        val userId: Long,
        val passwordHash: String,
        val role: UserRole,
        val reservedLockedUntil: Instant?,
    ) : PasswordAttemptReservation
}

internal class MfaPasswordVerificationGate(
    private val userRepository: UserRepository,
    private val passwordService: PasswordService,
    private val tx: TransactionalRunner,
    private val auditLog: SecurityAuditLog? = null,
) {
    suspend fun <T> runWithVerifiedPassword(
        userId: Long,
        currentPassword: String,
        eventType: SecurityAuditEventType,
        onVerifiedInTx: suspend (user: User) -> AppResult<T, MfaError>,
    ): AppResult<T, MfaError> {
        val reserved =
            reserveVerifiedPasswordAttempt(
                userId = userId,
                currentPassword = currentPassword,
                eventType = eventType,
            ).getOrElse { error -> return AppResult.Error(error) }

        return tx.transactional {
            validateReservedUserInTx(
                userId = userId,
                reserved = reserved,
                eventType = eventType,
            ).flatMap { user -> onVerifiedInTx(user) }
        }
    }

    private suspend fun reserveVerifiedPasswordAttempt(
        userId: Long,
        currentPassword: String,
        eventType: SecurityAuditEventType,
    ): AppResult<PasswordAttemptReservation.Reserved, MfaError> =
        when (val reservation = reservePasswordAttempt(userId = userId, eventType = eventType)) {
            PasswordAttemptReservation.MissingUser -> {
                AppResult.Error(MfaError.INVALID_CREDENTIALS)
            }

            PasswordAttemptReservation.AlreadyLocked -> {
                AppResult.Error(MfaError.ACCOUNT_LOCKED)
            }

            is PasswordAttemptReservation.Reserved -> {
                verifyReservedPassword(
                    userId = userId,
                    currentPassword = currentPassword,
                    reserved = reservation,
                    eventType = eventType,
                )
            }
        }

    private suspend fun verifyReservedPassword(
        userId: Long,
        currentPassword: String,
        reserved: PasswordAttemptReservation.Reserved,
        eventType: SecurityAuditEventType,
    ): AppResult<PasswordAttemptReservation.Reserved, MfaError> {
        if (passwordService.verifyPassword(password = currentPassword, hash = reserved.passwordHash)) {
            return AppResult.Success(reserved)
        }
        val error =
            if (reserved.reservedLockedUntil != null) {
                MfaError.ACCOUNT_LOCKED
            } else {
                MfaError.INVALID_CREDENTIALS
            }
        recordPasswordFailureAudit(
            userId = userId,
            actorRole = reserved.role,
            eventType = eventType,
            reasonCode = error.name,
        )
        return AppResult.Error(error)
    }

    private suspend fun reservePasswordAttempt(
        userId: Long,
        eventType: SecurityAuditEventType,
    ): PasswordAttemptReservation =
        tx.transactional {
            val user =
                userRepository.findUserByIdForUpdate(userId)
                    ?: return@transactional PasswordAttemptReservation.MissingUser
            val databaseNow = userRepository.currentDatabaseTime()
            if (user.isLockedAt(databaseNow)) {
                auditLog.appendMfaAudit(
                    occurredAt = databaseNow,
                    eventType = eventType,
                    outcome = SecurityAuditOutcome.FAILED,
                    userId = userId,
                    actorRole = user.role,
                    reasonCode = REASON_ACCOUNT_LOCKED,
                )
                return@transactional PasswordAttemptReservation.AlreadyLocked
            }

            val nextAttempts = user.failedLoginAttempts + 1
            val nextLockedUntil = LockoutPolicy.calculateLockUntil(nextAttempts, databaseNow)
            userRepository.updateLoginFailureState(
                userId = user.id,
                failedAttempts = nextAttempts,
                lockedUntil = nextLockedUntil,
            )
            PasswordAttemptReservation.Reserved(
                userId = user.id,
                passwordHash = user.passwordHash,
                role = user.role,
                reservedLockedUntil = nextLockedUntil,
            )
        }

    private suspend fun validateReservedUserInTx(
        userId: Long,
        reserved: PasswordAttemptReservation.Reserved,
        eventType: SecurityAuditEventType,
    ): AppResult<User, MfaError> {
        val currentUser =
            userRepository.findUserByIdForUpdate(userId)
                ?: return AppResult.Error(MfaError.INVALID_CREDENTIALS)
        if (currentUser.passwordHash != reserved.passwordHash) {
            return AppResult.Error(MfaError.INVALID_CREDENTIALS)
        }
        val databaseNow = userRepository.currentDatabaseTime()
        val isLockedConcurrently =
            currentUser.isLockedAt(databaseNow) && currentUser.lockedUntil != reserved.reservedLockedUntil
        if (isLockedConcurrently) {
            auditLog.appendMfaAudit(
                occurredAt = databaseNow,
                eventType = eventType,
                outcome = SecurityAuditOutcome.FAILED,
                userId = userId,
                actorRole = currentUser.role,
                reasonCode = REASON_ACCOUNT_LOCKED,
            )
            return AppResult.Error(MfaError.ACCOUNT_LOCKED)
        }
        return AppResult.Success(currentUser)
    }

    private suspend fun recordPasswordFailureAudit(
        userId: Long,
        actorRole: UserRole,
        eventType: SecurityAuditEventType,
        reasonCode: String,
    ) {
        if (auditLog == null) return
        tx.transactional {
            auditLog.appendMfaAudit(
                occurredAt = userRepository.currentDatabaseTime(),
                eventType = eventType,
                outcome = SecurityAuditOutcome.FAILED,
                userId = userId,
                actorRole = actorRole,
                reasonCode = reasonCode,
            )
        }
    }
}

internal fun SecurityAuditLog?.appendMfaVerificationFailed(
    occurredAt: Instant,
    userId: Long,
    actorRole: UserRole?,
) {
    appendMfaAudit(
        occurredAt = occurredAt,
        eventType = SecurityAuditEventType.MFA_VERIFICATION_FAILED,
        outcome = SecurityAuditOutcome.FAILED,
        userId = userId,
        actorRole = actorRole,
        reasonCode = MfaError.INVALID_MFA_CODE.name,
    )
}

@Suppress("CanBeNonNullable") // Optional role for login-path failures before role resolution.
internal fun SecurityAuditLog?.appendMfaAudit(
    occurredAt: Instant,
    eventType: SecurityAuditEventType,
    outcome: SecurityAuditOutcome,
    userId: Long,
    actorRole: UserRole? = null,
    reasonCode: String? = null,
) {
    this?.appendInCurrentTransaction(
        SecurityAuditEntry(
            occurredAt = occurredAt,
            eventType = eventType,
            outcome = outcome,
            actorUserId = userId,
            actorRole = actorRole?.name,
            targetType = TARGET_TYPE_USER,
            targetId = userId.toString(),
            reasonCode = reasonCode,
        ),
    )
}
