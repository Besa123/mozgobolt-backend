/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.routing.dto.response

import com.mozgobolt.feature.sync.domain.model.SyncEvent
import com.mozgobolt.feature.sync.domain.model.SyncPage
import kotlinx.serialization.Serializable

@Serializable
data class SyncEventResponseDto(
    val id: Long,
    val entityType: String,
    val entityId: Long,
    val operation: String,
    val occurredAt: String,
)

fun SyncEvent.toResponseDto() =
    SyncEventResponseDto(
        id = id,
        entityType = entityTypeName,
        entityId = entityId,
        operation = operationName,
        occurredAt = occurredAt.toString(),
    )

@Serializable
data class SyncPageResponseDto(
    val events: List<SyncEventResponseDto>,
    val nextCursor: Long,
    val hasMore: Boolean,
)

fun SyncPage.toResponseDto() =
    SyncPageResponseDto(
        events = events.map { it.toResponseDto() },
        nextCursor = nextCursor,
        hasMore = hasMore,
    )
