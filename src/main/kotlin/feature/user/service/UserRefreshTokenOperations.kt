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
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.model.AuthResponse
import com.mozgobolt.feature.user.domain.model.RefreshError
import com.mozgobolt.feature.user.domain.model.TokenValidationResult
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.isDpopBindingMatch
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentSessionTerminator
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Instant
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}

private data class RefreshExecutionOutcome(
    val result: AppResult<AuthResponse, RefreshError>,
    val reusedFamilyId: String? = null,
    val endedAssignment: VehicleAssignment? = null,
)

internal class UserRefreshTokenOperations(
    private val userRepository: UserRepository,
    private val tokenManager: TokenManager,
    private val tx: TransactionalRunner,
    private val revocationBus: SessionRevocationBus? = null,
    private val auditLog: SecurityAuditLog? = null,
    private val vehicleAssignmentSessionTerminator: VehicleAssignmentSessionTerminator? = null,
) {
    suspend fun refreshToken(
        oldRefreshToken: String,
        dpopJkt: String?,
        userAgentSummary: String?,
    ): AppResult<AuthResponse, RefreshError> {
        val userId =
            tokenManager.verifyAndGetUserIdFromRefreshToken(oldRefreshToken)
                ?: return AppResult.Error(RefreshError.INVALID_CREDENTIALS)

        val candidateHashes = tokenManager.candidateTokenHashesForLookup(oldRefreshToken)
        val refreshOutcome =
            tx.transactional {
                val user =
                    userRepository.findUserByIdForUpdate(userId)
                        ?: return@transactional RefreshExecutionOutcome(
                            AppResult.Error(RefreshError.INVALID_CREDENTIALS),
                        )

                when (val result = userRepository.validateAndRevokeRefreshToken(userId, candidateHashes, dpopJkt)) {
                    is TokenValidationResult.Valid -> {
                        RefreshExecutionOutcome(issueRotatedTokens(user, result, userAgentSummary))
                    }

                    is TokenValidationResult.AlreadyRevoked -> {
                        handleAlreadyRevokedRefreshToken(user, result, dpopJkt)
                    }

                    TokenValidationResult.DpopMismatch -> {
                        RefreshExecutionOutcome(AppResult.Error(RefreshError.INVALID_DPOP_PROOF))
                    }

                    is TokenValidationResult.NotFound -> {
                        RefreshExecutionOutcome(AppResult.Error(RefreshError.INVALID_CREDENTIALS))
                    }
                }
            }
        refreshOutcome.reusedFamilyId?.let { familyId -> revocationBus?.notifyFamilyRevoked(userId, familyId) }
        refreshOutcome.endedAssignment?.let { vehicleAssignmentSessionTerminator?.notifyEndedAssignments(listOf(it)) }
        return refreshOutcome.result
    }

    private suspend fun issueRotatedTokens(
        user: User,
        valid: TokenValidationResult.Valid,
        userAgentSummary: String?,
    ): AppResult<AuthResponse, RefreshError> {
        val issuedAt = userRepository.currentDatabaseTime()
        val familyExpiresAt = valid.familyExpiresAt
        if (familyExpiresAt <= issuedAt) {
            return AppResult.Error(RefreshError.INVALID_CREDENTIALS)
        }
        val refreshToken =
            tokenManager.generateRefreshToken(
                userId = user.id,
                issuedAt = issuedAt,
                familyExpiresAt = familyExpiresAt,
            )

        val newTokenId =
            userRepository.saveRefreshToken(
                userId = user.id,
                token = tokenManager.hashTokenForStorage(refreshToken.token),
                familyId = valid.familyId,
                tokenExpiresAt = refreshToken.expiresAt,
                familyExpiresAt = familyExpiresAt,
                dpopJkt = valid.dpopJkt,
                userAgentSummary = userAgentSummary,
                lastUsedAt = issuedAt,
            )
        userRepository.markRefreshTokenRotated(
            tokenId = valid.tokenId,
            rotatedToTokenId = newTokenId,
            rotatedAt = issuedAt,
        )
        val accessToken =
            tokenManager.generateAccessToken(
                userId = user.id,
                role = user.role.name,
                familyId = valid.familyId,
                issuedAt = issuedAt,
                dpopJkt = valid.dpopJkt,
            )

        return AppResult.Success(
            AuthResponse(accessToken = accessToken, refreshToken = refreshToken.token),
        )
    }

    private suspend fun handleAlreadyRevokedRefreshToken(
        user: User,
        alreadyRevoked: TokenValidationResult.AlreadyRevoked,
        callerDpopJkt: String?,
    ): RefreshExecutionOutcome {
        val databaseNow = userRepository.currentDatabaseTime()
        val isDpopMatched = isDpopBindingMatch(storedDpopJkt = alreadyRevoked.dpopJkt, callerDpopJkt = callerDpopJkt)
        if (isDpopMatched && isWithinRotationGraceWindow(alreadyRevoked, databaseNow)) {
            logger.info {
                "Concurrent refresh detected within rotation grace period for user ${user.id}."
            }
            return RefreshExecutionOutcome(result = AppResult.Error(RefreshError.REFRESH_ALREADY_ROTATED))
        }
        logger.warn {
            "Refresh token reuse detected for user ${user.id}. " +
                "Revoking the token family — possible token theft."
        }
        userRepository.revokeTokenFamily(alreadyRevoked.familyId)
        val endedAssignment =
            vehicleAssignmentSessionTerminator?.endActiveAssignmentForSession(user.id, alreadyRevoked.familyId)
        auditLog?.appendInCurrentTransaction(
            SecurityAuditEntry(
                occurredAt = databaseNow,
                eventType = SecurityAuditEventType.TOKEN_REFRESH_REUSE_DETECTED,
                outcome = SecurityAuditOutcome.DENIED,
                actorUserId = user.id,
                actorRole = user.role.name,
                sessionId = alreadyRevoked.familyId,
                targetType = "USER",
                targetId = user.id.toString(),
                reasonCode = "TOKEN_REUSE_DETECTED",
            ),
        )
        return RefreshExecutionOutcome(
            result = AppResult.Error(RefreshError.TOKEN_REUSE_DETECTED),
            reusedFamilyId = alreadyRevoked.familyId,
            endedAssignment = endedAssignment,
        )
    }

    private suspend fun isWithinRotationGraceWindow(
        alreadyRevoked: TokenValidationResult.AlreadyRevoked,
        databaseNow: Instant,
    ): Boolean {
        val rotatedAt = alreadyRevoked.rotatedAt ?: return false
        val rotatedToTokenId = alreadyRevoked.rotatedToTokenId ?: return false
        val graceDeadline = rotatedAt.plus(REFRESH_ROTATION_GRACE_PERIOD.toJavaDuration())
        return databaseNow.isBefore(graceDeadline) &&
            userRepository.isRefreshTokenActive(rotatedToTokenId, databaseNow)
    }
}
