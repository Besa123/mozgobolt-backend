/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.domain

/**
 * Checks whether a user's personal data processing is currently restricted under GDPR Art. 18.
 */
fun interface UserRestrictionChecker {
    /** Returns `true` when [userId] has an active processing restriction. */
    suspend fun isProcessingRestricted(userId: Long): Boolean

    /** Returns the subset of [userIds] that currently have an active processing restriction. */
    suspend fun findRestrictedUserIds(userIds: Set<Long>): Set<Long> =
        userIds.filterTo(LinkedHashSet()) { isProcessingRestricted(it) }
}
