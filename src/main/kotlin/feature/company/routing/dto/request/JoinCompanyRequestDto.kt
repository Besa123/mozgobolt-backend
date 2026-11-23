/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.routing.dto.request

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import kotlinx.serialization.Serializable

@Serializable
data class JoinCompanyRequestDto(
    val inviteCode: String,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            if (inviteCode.isBlank()) {
                add(
                    ValidationIssue(
                        pointer = "/inviteCode",
                        code = ValidationCodes.REQUIRED,
                        detail = "Invite code is required",
                    ),
                )
            }
        }
}
