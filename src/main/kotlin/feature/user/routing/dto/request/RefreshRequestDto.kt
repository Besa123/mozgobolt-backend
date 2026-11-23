/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing.dto.request

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import kotlinx.serialization.Serializable

@Serializable
data class RefreshRequestDto(
    val refreshToken: String,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            if (refreshToken.isBlank()) {
                add(
                    ValidationIssue(
                        pointer = "/refreshToken",
                        code = ValidationCodes.REQUIRED,
                        detail = "Refresh token is required",
                    ),
                )
            }
        }
}
