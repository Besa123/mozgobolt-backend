/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.audit.SecurityAuditEntry
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditLog
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.feature.compliance.domain.ErasureTombstoneRecorder
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.NoOpErasureTombstoneRecorder
import com.mozgobolt.feature.compliance.domain.NoOpLegalHoldChecker
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationRepository
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.UserSessionService
import com.mozgobolt.feature.user.domain.model.AccountDeletionError
import com.mozgobolt.feature.user.domain.model.ActiveSessionInfo
import com.mozgobolt.feature.user.domain.model.LockoutPolicy
import com.mozgobolt.feature.user.domain.model.SessionRevocationError
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.domain.model.isLockedAt
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentSessionTerminator
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import org.postgresql.util.PSQLException
import java.sql.SQLException
import java.time.Instant

private const val REASON_ACCOUNT_LOCKED = "ACCOUNT_LOCKED"

private sealed interface DeletionReservation {
    data object MissingUser : DeletionReservation

    data object AlreadyLocked : DeletionReservation

    data class Reserved(
        val passwordHash: String,
        val role: UserRole,
        val lockedUntil: Instant?,
    ) : DeletionReservation
}

class UserSessionServiceI(
    private val userRepository: UserRepository,
    private val passwordService: PasswordService,
    private val vehicleAssignmentSessionTerminator: VehicleAssignmentSessionTerminator,
    private val accountDeletionSyncChangePlanner: AccountDeletionSyncChangePlanner,
    private val syncService: SyncService,
    private val tx: TransactionalRunner,
    private val revocationBus: SessionRevocationBus? = null,
    private val idempotencyEraser: (suspend (userId: Long) -> Unit)? = null,
    private val auditLog: SecurityAuditLog? = null,
    private val deviceInstallationRepository: DeviceInstallationRepository? = null,
    private val legalHoldChecker: LegalHoldChecker = NoOpLegalHoldChecker,
    private val erasureTombstoneRecorder: ErasureTombstoneRecorder = NoOpErasureTombstoneRecorder,
    private val vehiclePhotoConsentEraser: suspend (userId: Long) -> Int = { 0 },
    private val moderationReportEraser: suspend (userId: Long) -> Int = { 0 },
    private val tokenManager: TokenManager? = null,
) : UserSessionService {
    override suspend fun logoutUser(
        userId: Long,
        familyId: String,
    ) {
        val endedAssignment =
            tx.transactional {
                val user = userRepository.findUserByIdForUpdate(userId) ?: return@transactional null
                userRepository.revokeTokenFamily(familyId)
                auditLog?.appendInCurrentTransaction(
                    SecurityAuditEntry(
                        occurredAt = userRepository.currentDatabaseTime(),
                        eventType = SecurityAuditEventType.LOGOUT,
                        outcome = SecurityAuditOutcome.SUCCEEDED,
                        actorUserId = userId,
                        actorRole = user.role.name,
                        sessionId = familyId,
                        targetType = "USER",
                        targetId = userId.toString(),
                    ),
                )
                vehicleAssignmentSessionTerminator.endActiveAssignmentForSession(userId, familyId)
            }
        revocationBus?.notifyFamilyRevoked(userId, familyId)
        endedAssignment?.let { vehicleAssignmentSessionTerminator.notifyEndedAssignments(listOf(it)) }
    }

    override suspend fun logoutAllSessions(userId: Long) {
        val endedAssignment =
            tx.transactional {
                val user = userRepository.findUserByIdForUpdate(userId) ?: return@transactional null
                userRepository.revokeAllTokensForUser(userId)
                deviceInstallationRepository?.deleteAllForUser(userId)
                auditLog?.appendInCurrentTransaction(
                    SecurityAuditEntry(
                        occurredAt = userRepository.currentDatabaseTime(),
                        eventType = SecurityAuditEventType.LOGOUT,
                        outcome = SecurityAuditOutcome.SUCCEEDED,
                        actorUserId = userId,
                        actorRole = user.role.name,
                        targetType = "USER",
                        targetId = userId.toString(),
                        reasonCode = "ALL_SESSIONS",
                    ),
                )
                vehicleAssignmentSessionTerminator.endActiveAssignmentForVendor(userId)
            }
        revocationBus?.notifyUserRevoked(userId)
        endedAssignment?.let { vehicleAssignmentSessionTerminator.notifyEndedAssignments(listOf(it)) }
    }

    override suspend fun listActiveSessions(
        userId: Long,
        currentFamilyId: String,
    ): List<ActiveSessionInfo> =
        tx.transactional {
            val databaseNow = userRepository.currentDatabaseTime()
            userRepository.listActiveSessions(userId = userId, databaseNow = databaseNow).map { session ->
                ActiveSessionInfo(
                    familyId = session.familyId,
                    createdAt = session.createdAt,
                    lastUsedAt = session.lastUsedAt,
                    expiresAt = session.expiresAt,
                    userAgentSummary = session.userAgentSummary,
                    isDpopBound = session.isDpopBound,
                    isCurrent = session.familyId == currentFamilyId,
                )
            }
        }

    override suspend fun revokeSession(
        userId: Long,
        familyId: String,
    ): AppResult<Unit, SessionRevocationError> {
        val (wasRevoked, endedAssignment) =
            tx.transactional {
                val user = userRepository.findUserByIdForUpdate(userId) ?: return@transactional false to null
                val isRevoked = userRepository.revokeSessionFamilyForUser(userId = userId, familyId = familyId)
                if (!isRevoked) return@transactional false to null
                auditLog?.appendInCurrentTransaction(
                    SecurityAuditEntry(
                        occurredAt = userRepository.currentDatabaseTime(),
                        eventType = SecurityAuditEventType.SESSION_REVOKED,
                        outcome = SecurityAuditOutcome.SUCCEEDED,
                        actorUserId = userId,
                        actorRole = user.role.name,
                        sessionId = familyId,
                        targetType = "USER",
                        targetId = userId.toString(),
                    ),
                )
                val assignment = vehicleAssignmentSessionTerminator.endActiveAssignmentForSession(userId, familyId)
                true to assignment
            }
        if (!wasRevoked) {
            return AppResult.Error(SessionRevocationError.SESSION_NOT_FOUND)
        }
        revocationBus?.notifyFamilyRevoked(userId, familyId)
        endedAssignment?.let { vehicleAssignmentSessionTerminator.notifyEndedAssignments(listOf(it)) }
        return AppResult.Success(Unit)
    }

    override suspend fun findRefreshTokenFamilyId(
        userId: Long,
        rawRefreshToken: String,
    ): String? {
        val manager = tokenManager ?: return null
        val candidateHashes = manager.candidateTokenHashesForLookup(rawRefreshToken)
        return tx.transactional {
            userRepository.findRefreshTokenFamilyId(userId = userId, candidateTokenHashes = candidateHashes)
        }
    }

    override suspend fun deleteAccount(
        userId: Long,
        currentPassword: String,
    ): AppResult<Unit, AccountDeletionError> {
        val reserved =
            when (val reservation = reserveDeletionAttemptOrError(userId)) {
                is AppResult.Error -> return reservation
                is AppResult.Success -> reservation.data
            }

        if (!passwordService.verifyPassword(currentPassword, reserved.passwordHash)) {
            val reasonCode =
                if (reserved.lockedUntil != null) {
                    REASON_ACCOUNT_LOCKED
                } else {
                    AccountDeletionError.INVALID_CREDENTIALS.name
                }
            recordAccountDeletionFailure(userId = userId, actorRole = reserved.role, reasonCode = reasonCode)
            return AppResult.Error(AccountDeletionError.INVALID_CREDENTIALS)
        }

        val (result, activeAssignment) = executeAccountDeletionHandlingConstraint(userId, reserved)
        if (result is AppResult.Success) {
            revocationBus?.notifyUserRevoked(userId)
            activeAssignment?.let {
                vehicleAssignmentSessionTerminator.notifyEndedAssignments(listOf(it))
            }
        }
        return result
    }

    private suspend fun executeAccountDeletionHandlingConstraint(
        userId: Long,
        reserved: DeletionReservation.Reserved,
    ): Pair<AppResult<Unit, AccountDeletionError>, VehicleAssignment?> =
        try {
            executeAccountDeletion(userId, reserved)
        } catch (failure: SQLException) {
            if (failure.isLastCompanyAdminDeleteViolation()) {
                resetFailedLoginsIfUnchanged(userId, reserved)
                AppResult.Error(AccountDeletionError.LAST_COMPANY_ADMIN) to null
            } else {
                throw failure
            }
        }

    private suspend fun reserveDeletionAttemptOrError(
        userId: Long,
    ): AppResult<DeletionReservation.Reserved, AccountDeletionError> =
        when (val reservation = reserveDeletionAttempt(userId)) {
            DeletionReservation.MissingUser -> AppResult.Error(AccountDeletionError.USER_NOT_FOUND)
            DeletionReservation.AlreadyLocked -> AppResult.Error(AccountDeletionError.INVALID_CREDENTIALS)
            is DeletionReservation.Reserved -> AppResult.Success(reservation)
        }

    private suspend fun reserveDeletionAttempt(userId: Long): DeletionReservation =
        tx.transactional {
            val user =
                userRepository.findUserByIdForUpdate(userId)
                    ?: return@transactional DeletionReservation.MissingUser
            val databaseNow = userRepository.currentDatabaseTime()
            if (user.isLockedAt(databaseNow)) {
                appendDeletionAudit(
                    occurredAt = databaseNow,
                    userId = userId,
                    actorRole = user.role,
                    outcome = SecurityAuditOutcome.FAILED,
                    reasonCode = REASON_ACCOUNT_LOCKED,
                )
                return@transactional DeletionReservation.AlreadyLocked
            }

            val nextAttempts = user.failedLoginAttempts + 1
            val nextLockedUntil = LockoutPolicy.calculateLockUntil(nextAttempts, databaseNow)
            userRepository.updateLoginFailureState(
                userId = user.id,
                failedAttempts = nextAttempts,
                lockedUntil = nextLockedUntil,
            )
            DeletionReservation.Reserved(
                passwordHash = user.passwordHash,
                role = user.role,
                lockedUntil = nextLockedUntil,
            )
        }

    private suspend fun resetFailedLoginsIfUnchanged(
        userId: Long,
        reserved: DeletionReservation.Reserved,
    ) {
        tx.transactional {
            val currentUser = userRepository.findUserByIdForUpdate(userId) ?: return@transactional
            val databaseNow = userRepository.currentDatabaseTime()
            if (isLockStateUnchanged(currentUser, reserved, databaseNow)) {
                userRepository.resetFailedLogins(userId)
            }
        }
    }

    private fun isLockStateUnchanged(
        currentUser: User,
        reserved: DeletionReservation.Reserved,
        databaseNow: Instant,
    ): Boolean =
        currentUser.passwordHash == reserved.passwordHash &&
            (!currentUser.isLockedAt(databaseNow) || currentUser.lockedUntil == reserved.lockedUntil)

    private suspend fun executeAccountDeletion(
        userId: Long,
        reserved: DeletionReservation.Reserved,
    ): Pair<AppResult<Unit, AccountDeletionError>, VehicleAssignment?> =
        tx.transactional {
            setSystemRlsScopeInCurrentTransaction()
            val currentUser =
                userRepository.findUserByIdForDelete(userId)
                    ?: return@transactional AppResult.Error(AccountDeletionError.USER_NOT_FOUND) to null
            val databaseNow = userRepository.currentDatabaseTime()
            val rejectionReason = deletionRejectionReason(currentUser, reserved, databaseNow)
            if (rejectionReason != null) {
                appendDeletionAudit(
                    occurredAt = databaseNow,
                    userId = userId,
                    actorRole = currentUser.role,
                    outcome = SecurityAuditOutcome.FAILED,
                    reasonCode = rejectionReason,
                )
                return@transactional AppResult.Error(AccountDeletionError.INVALID_CREDENTIALS) to null
            }

            if (legalHoldChecker.hasActiveHoldForUser(userId)) {
                return@transactional rejectDeletionForLegalHold(currentUser, reserved, databaseNow) to null
            }

            // The user-row lock prevents a concurrent FK-backed assignment from committing
            // after this snapshot. Deletion cascades the assignment; clear its live-map
            // entry only after the account transaction commits.
            val activeAssignment = vehicleAssignmentSessionTerminator.findActiveForVendor(userId)
            val syncChanges = accountDeletionSyncChangePlanner(userId)
            userRepository.revokeAllTokensForUser(userId)
            if (!userRepository.deleteUser(userId)) {
                return@transactional AppResult.Error(AccountDeletionError.USER_NOT_FOUND) to null
            }
            recordDeletionArtifacts(
                userId = userId,
                actorRole = currentUser.role,
                databaseNow = databaseNow,
                syncChanges = syncChanges,
            )

            AppResult.Success(Unit) to activeAssignment
        }

    private suspend fun rejectDeletionForLegalHold(
        currentUser: User,
        reserved: DeletionReservation.Reserved,
        databaseNow: Instant,
    ): AppResult<Unit, AccountDeletionError> {
        if (isLockStateUnchanged(currentUser, reserved, databaseNow)) {
            userRepository.resetFailedLogins(currentUser.id)
        }
        appendDeletionAudit(
            occurredAt = databaseNow,
            userId = currentUser.id,
            actorRole = currentUser.role,
            outcome = SecurityAuditOutcome.FAILED,
            reasonCode = AccountDeletionError.LEGAL_HOLD_ACTIVE.name,
        )
        return AppResult.Error(AccountDeletionError.LEGAL_HOLD_ACTIVE)
    }

    private suspend fun recordDeletionArtifacts(
        userId: Long,
        actorRole: UserRole,
        databaseNow: Instant,
        syncChanges: List<SyncChange>,
    ) {
        // Keyed HMAC erasure tombstone enables backup/PITR erasure replay without storing PII.
        erasureTombstoneRecorder.recordUserErasure(userId, databaseNow)
        // idempotency_keys has no FK to users; erase cached response bodies in the same TX.
        idempotencyEraser?.invoke(userId)
        // vehicles.photo_consent_attested_by_user_id and content_reports have no FK to users.
        check(vehiclePhotoConsentEraser(userId) >= 0) { "vehiclePhotoConsentEraser returned negative row count" }
        check(moderationReportEraser(userId) >= 0) { "moderationReportEraser returned negative row count" }
        // security_audit_log has no FK to users; record permanent deletion atomically.
        appendDeletionAudit(
            occurredAt = databaseNow,
            userId = userId,
            actorRole = actorRole,
            outcome = SecurityAuditOutcome.SUCCEEDED,
        )
        // The deleted user's sync rows cascade; preserve tombstones for surviving company members.
        if (syncChanges.isNotEmpty()) syncService.recordChanges(syncChanges)
    }

    private fun deletionRejectionReason(
        currentUser: User,
        reserved: DeletionReservation.Reserved,
        databaseNow: Instant,
    ): String? {
        val isLockedConcurrently =
            currentUser.isLockedAt(databaseNow) && currentUser.lockedUntil != reserved.lockedUntil
        return when {
            currentUser.passwordHash != reserved.passwordHash -> AccountDeletionError.INVALID_CREDENTIALS.name
            isLockedConcurrently -> REASON_ACCOUNT_LOCKED
            else -> null
        }
    }

    private suspend fun recordAccountDeletionFailure(
        userId: Long,
        actorRole: UserRole,
        reasonCode: String,
    ) {
        if (auditLog == null) return
        tx.transactional {
            appendDeletionAudit(
                occurredAt = userRepository.currentDatabaseTime(),
                userId = userId,
                actorRole = actorRole,
                outcome = SecurityAuditOutcome.FAILED,
                reasonCode = reasonCode,
            )
        }
    }

    private fun appendDeletionAudit(
        occurredAt: Instant,
        userId: Long,
        actorRole: UserRole,
        outcome: SecurityAuditOutcome,
        reasonCode: String? = null,
    ) {
        auditLog?.appendInCurrentTransaction(
            SecurityAuditEntry(
                occurredAt = occurredAt,
                eventType = SecurityAuditEventType.ACCOUNT_DELETED,
                outcome = outcome,
                actorUserId = userId,
                actorRole = actorRole.name,
                targetType = "USER",
                targetId = userId.toString(),
                reasonCode = reasonCode,
            ),
        )
    }
}

private fun Throwable.isLastCompanyAdminDeleteViolation(): Boolean =
    generateSequence<Throwable>(this) { it.cause }
        .filterIsInstance<PSQLException>()
        .any {
            it.sqlState == "23514" &&
                it.serverErrorMessage?.constraint == "users_last_company_admin_delete"
        }
