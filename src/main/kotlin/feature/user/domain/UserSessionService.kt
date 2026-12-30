/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.user.domain.model.AccountDeletionError
import com.mozgobolt.feature.user.domain.model.ActiveSessionInfo
import com.mozgobolt.feature.user.domain.model.SessionRevocationError

/** Account session and lifecycle operations. */
interface UserSessionService {
    /** Revokes one refresh-token family belonging to [userId]. */
    suspend fun logoutUser(
        userId: Long,
        familyId: String,
    )

    /** Revokes every refresh-token family belonging to [userId]. */
    suspend fun logoutAllSessions(userId: Long)

    /** Lists active session families for [userId], marking [currentFamilyId] as current. */
    suspend fun listActiveSessions(
        userId: Long,
        currentFamilyId: String,
    ): List<ActiveSessionInfo> = emptyList()

    /** Revokes one active session family owned by [userId], returning `SESSION_NOT_FOUND` if absent/unowned. */
    suspend fun revokeSession(
        userId: Long,
        familyId: String,
    ): AppResult<Unit, SessionRevocationError> = AppResult.Error(SessionRevocationError.SESSION_NOT_FOUND)

    /**
     * Returns the session `familyId` for [rawRefreshToken] when it belongs to [userId]
     * (including revoked or rotated tokens), or `null` otherwise.
     */
    suspend fun findRefreshTokenFamilyId(
        userId: Long,
        rawRefreshToken: String,
    ): String? = null

    /**
     * Deletes the account after verifying [currentPassword]. Shared membership and assignment
     * tombstones are committed for remaining company members with the account deletion.
     */
    suspend fun deleteAccount(
        userId: Long,
        currentPassword: String,
    ): AppResult<Unit, AccountDeletionError>
}
