/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.domain.model

data class SyncChange(
    val userId: Long,
    val entityType: SyncEntityType,
    val entityId: Long,
    val operation: SyncOperation,
    val originDeviceId: String? = null,
) {
    companion object {
        /** Creates one user-scoped change per distinct recipient in deterministic lock order. */
        fun forUsers(
            userIds: Iterable<Long>,
            entityType: SyncEntityType,
            entityId: Long,
            operation: SyncOperation,
        ): List<SyncChange> =
            userIds.toSet().sorted().map { userId ->
                SyncChange(
                    userId = userId,
                    entityType = entityType,
                    entityId = entityId,
                    operation = operation,
                )
            }
    }
}
