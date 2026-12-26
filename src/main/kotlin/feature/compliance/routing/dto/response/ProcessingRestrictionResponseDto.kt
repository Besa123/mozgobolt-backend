/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing.dto.response

import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionStatus
import kotlinx.serialization.Serializable

@Serializable
data class ProcessingRestrictionResponseDto(
    val state: String,
    val reason: String?,
    val restrictedAt: String?,
)

fun ProcessingRestrictionStatus.toResponseDto(): ProcessingRestrictionResponseDto =
    ProcessingRestrictionResponseDto(
        state = state.name,
        reason = reason,
        restrictedAt = restrictedAt?.toString(),
    )
