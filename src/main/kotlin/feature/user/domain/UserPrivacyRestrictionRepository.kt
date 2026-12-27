/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain

import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionStatus
import java.time.Instant

/** Persistence boundary for GDPR Art. 18 processing restriction state on user accounts. */
interface UserPrivacyRestrictionRepository {
    /** Reads the current processing restriction state for [userId], or `null` if the account does not exist. */
    suspend fun findProcessingRestriction(userId: Long): ProcessingRestrictionStatus?

    /** Updates [userId]'s processing restriction state, reason, and timestamp; returns whether a row was updated. */
    suspend fun updateProcessingRestriction(
        userId: Long,
        state: ProcessingRestrictionState,
        reason: String?,
        restrictedAt: Instant?,
    ): Boolean

    /** Returns `true` when [userId] has a processing restriction other than [ProcessingRestrictionState.NONE]. */
    suspend fun isProcessingRestricted(userId: Long): Boolean

    /** Returns the subset of [userIds] with a processing restriction other than [ProcessingRestrictionState.NONE]. */
    suspend fun findRestrictedUserIds(userIds: Set<Long>): Set<Long> =
        userIds.filterTo(LinkedHashSet()) { isProcessingRestricted(it) }
}
