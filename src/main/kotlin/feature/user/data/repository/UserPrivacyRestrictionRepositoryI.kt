/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.repository

import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.domain.UserPrivacyRestrictionRepository
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionStatus
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant

class UserPrivacyRestrictionRepositoryI : UserPrivacyRestrictionRepository {
    override suspend fun findProcessingRestriction(userId: Long): ProcessingRestrictionStatus? =
        UsersTable
            .select(
                UsersTable.processingRestrictionState,
                UsersTable.restrictionReason,
                UsersTable.restrictedAt,
            )
            .where { UsersTable.id eq userId }
            .singleOrNull()
            ?.let { row ->
                ProcessingRestrictionStatus(
                    state = row[UsersTable.processingRestrictionState],
                    reason = row[UsersTable.restrictionReason],
                    restrictedAt = row[UsersTable.restrictedAt],
                )
            }

    override suspend fun updateProcessingRestriction(
        userId: Long,
        state: ProcessingRestrictionState,
        reason: String?,
        restrictedAt: Instant?,
    ): Boolean =
        UsersTable.update(where = { UsersTable.id eq userId }) {
            it[processingRestrictionState] = state
            it[restrictionReason] = reason
            it[UsersTable.restrictedAt] = restrictedAt
            it[version] = UsersTable.version + 1L
        } > 0

    override suspend fun isProcessingRestricted(userId: Long): Boolean {
        val state =
            UsersTable
                .select(UsersTable.processingRestrictionState)
                .where { UsersTable.id eq userId }
                .singleOrNull()
                ?.get(UsersTable.processingRestrictionState)
        return state != null && state != ProcessingRestrictionState.NONE
    }

    override suspend fun findRestrictedUserIds(userIds: Set<Long>): Set<Long> {
        if (userIds.isEmpty()) return emptySet()
        return UsersTable
            .select(UsersTable.id)
            .where {
                (UsersTable.id inList userIds) and
                    (UsersTable.processingRestrictionState neq ProcessingRestrictionState.NONE)
            }.mapTo(LinkedHashSet()) { it[UsersTable.id].value }
    }
}
