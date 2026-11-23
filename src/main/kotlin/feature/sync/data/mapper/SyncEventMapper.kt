/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.data.mapper

import com.mozgobolt.feature.sync.data.database.SyncEventsTable
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncEvent
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import org.jetbrains.exposed.v1.core.ResultRow

fun ResultRow.toSyncEvent(): SyncEvent {
    val entityTypeName = this[SyncEventsTable.entityType]
    val operationName = this[SyncEventsTable.operation]

    return SyncEvent(
        id = this[SyncEventsTable.id],
        userId = this[SyncEventsTable.userId],
        entityType = SyncEntityType.entries.firstOrNull { it.name == entityTypeName },
        entityId = this[SyncEventsTable.entityId],
        operation = SyncOperation.entries.firstOrNull { it.name == operationName },
        occurredAt = this[SyncEventsTable.occurredAt],
        entityTypeName = entityTypeName,
        operationName = operationName,
    )
}
