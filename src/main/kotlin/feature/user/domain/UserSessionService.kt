/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.user.domain.model.AccountDeletionError

/** Account session and lifecycle operations. */
interface UserSessionService {
    /** Revokes one refresh-token family belonging to [userId]. */
    suspend fun logoutUser(
        userId: Long,
        familyId: String,
    )

    /** Revokes every refresh-token family belonging to [userId]. */
    suspend fun logoutAllSessions(userId: Long)

    /**
     * Deletes the account after verifying [currentPassword]. Shared membership and assignment
     * tombstones are committed for remaining company members with the account deletion.
     */
    suspend fun deleteAccount(
        userId: Long,
        currentPassword: String,
    ): AppResult<Unit, AccountDeletionError>
}
