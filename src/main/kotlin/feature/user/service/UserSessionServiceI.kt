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
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.UserSessionService
import com.mozgobolt.feature.user.domain.model.AccountDeletionError
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentSessionTerminator
import org.postgresql.util.PSQLException
import java.sql.SQLException

@Suppress("LongParameterList") // Explicit ports for one transactional user-session boundary.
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

    @Suppress("ReturnCount")
    override suspend fun deleteAccount(
        userId: Long,
        currentPassword: String,
    ): AppResult<Unit, AccountDeletionError> {
        val user =
            tx.transactional { userRepository.findUserById(userId) }
                ?: return AppResult.Error(AccountDeletionError.USER_NOT_FOUND)
        if (!passwordService.verifyPassword(currentPassword, user.passwordHash)) {
            return AppResult.Error(AccountDeletionError.INVALID_CREDENTIALS)
        }

        val outcome =
            try {
                tx.transactional {
                    val currentUser =
                        userRepository.findUserByIdForUpdate(userId)
                            ?: return@transactional AppResult.Error(AccountDeletionError.USER_NOT_FOUND) to null

                    if (currentUser.passwordHash != user.passwordHash) {
                        return@transactional AppResult.Error(AccountDeletionError.INVALID_CREDENTIALS) to null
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
                    // idempotency_keys has no FK to users; erase cached response bodies in the same TX.
                    idempotencyEraser?.invoke(userId)
                    // security_audit_log has no FK to users; record permanent deletion atomically.
                    auditLog?.appendInCurrentTransaction(
                        SecurityAuditEntry(
                            occurredAt = userRepository.currentDatabaseTime(),
                            eventType = SecurityAuditEventType.ACCOUNT_DELETED,
                            outcome = SecurityAuditOutcome.SUCCEEDED,
                            actorUserId = userId,
                            actorRole = currentUser.role.name,
                            targetType = "USER",
                            targetId = userId.toString(),
                        ),
                    )
                    // The deleted user's sync rows cascade; preserve tombstones for surviving company members.
                    if (syncChanges.isNotEmpty()) syncService.recordChanges(syncChanges)

                    AppResult.Success(Unit) to activeAssignment
                }
            } catch (failure: SQLException) {
                if (failure.isLastCompanyAdminDeleteViolation()) {
                    return AppResult.Error(AccountDeletionError.LAST_COMPANY_ADMIN)
                }
                throw failure
            }

        val (result, activeAssignment) = outcome
        if (result is AppResult.Success) {
            revocationBus?.notifyUserRevoked(userId)
            activeAssignment?.let {
                vehicleAssignmentSessionTerminator.notifyEndedAssignments(listOf(it))
            }
        }
        return result
    }
}

private fun Throwable.isLastCompanyAdminDeleteViolation(): Boolean =
    generateSequence<Throwable>(this) { it.cause }
        .filterIsInstance<PSQLException>()
        .any {
            it.sqlState == "23514" &&
                it.serverErrorMessage?.constraint == "users_last_company_admin_delete"
        }
