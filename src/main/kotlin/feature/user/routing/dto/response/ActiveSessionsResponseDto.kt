/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing.dto.response

import com.mozgobolt.feature.user.domain.model.ActiveSessionInfo
import kotlinx.serialization.Serializable

/** Public DTO representing one active session family owned by the caller. */
@Serializable
data class ActiveSessionResponseDto(
    val familyId: String,
    val createdAt: String,
    val lastUsedAt: String,
    val expiresAt: String,
    val userAgentSummary: String? = null,
    val isDpopBound: Boolean,
    val isCurrent: Boolean,
)

/** Root JSON object wrapping the caller's active sessions. */
@Serializable
data class ActiveSessionsResponseDto(
    val sessions: List<ActiveSessionResponseDto>,
)

internal fun ActiveSessionInfo.toResponseDto(): ActiveSessionResponseDto =
    ActiveSessionResponseDto(
        familyId = familyId,
        createdAt = createdAt.toString(),
        lastUsedAt = lastUsedAt.toString(),
        expiresAt = expiresAt.toString(),
        userAgentSummary = userAgentSummary,
        isDpopBound = isDpopBound,
        isCurrent = isCurrent,
    )
