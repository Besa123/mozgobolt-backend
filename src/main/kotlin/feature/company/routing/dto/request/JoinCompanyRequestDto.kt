/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.routing.dto.request

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import kotlinx.serialization.Serializable

private const val INVITE_CODE_POINTER = "/inviteCode"
private val CONTROL_OR_FORMAT_CHARS = Regex("""[\p{Cc}\p{Cf}]""")
private val INVITE_CODE_PATTERN = Regex("""^[A-Za-z0-9_-]+\z""")

@Serializable
data class JoinCompanyRequestDto(
    val inviteCode: String,
) : ValidatedRequest {
    override fun validateIssues() =
        if (inviteCode.isBlank()) {
            listOf(
                ValidationIssue(
                    pointer = INVITE_CODE_POINTER,
                    code = ValidationCodes.REQUIRED,
                    detail = "Invite code is required",
                ),
            )
        } else {
            buildList {
                if (inviteCode.length > CompanyConstraints.INVITE_CODE_LENGTH) {
                    add(
                        ValidationIssue(
                            pointer = INVITE_CODE_POINTER,
                            code = ValidationCodes.TOO_LONG,
                            detail = "Invite code must be ${CompanyConstraints.INVITE_CODE_LENGTH} characters or less",
                        ),
                    )
                }
                if (CONTROL_OR_FORMAT_CHARS.containsMatchIn(inviteCode) || !INVITE_CODE_PATTERN.matches(inviteCode)) {
                    add(
                        ValidationIssue(
                            pointer = INVITE_CODE_POINTER,
                            code = ValidationCodes.INVALID_FORMAT,
                            detail = "Invite code contains invalid characters",
                        ),
                    )
                }
            }
        }
}
