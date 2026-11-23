/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.routing.dto.response

import com.mozgobolt.feature.sync.domain.model.PubNubSyncAccess
import kotlinx.serialization.Serializable

@Serializable
data class PubNubSyncAccessResponseDto(
    val subscribeKey: String,
    val userId: String,
    val channel: String,
    val token: String,
    val ttlMinutes: Int,
)

fun PubNubSyncAccess.toResponseDto() =
    PubNubSyncAccessResponseDto(
        subscribeKey = subscribeKey,
        userId = userId,
        channel = channel,
        token = token,
        ttlMinutes = ttlMinutes,
    )
