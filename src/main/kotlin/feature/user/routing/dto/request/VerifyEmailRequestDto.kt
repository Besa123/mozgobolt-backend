/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing.dto.request

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import kotlinx.serialization.Serializable

@Serializable
data class VerifyEmailRequestDto(
    val token: String,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            if (token.isBlank()) {
                add(ValidationIssue(pointer = "/token", code = ValidationCodes.REQUIRED, detail = "Token is required"))
            }
        }
}
