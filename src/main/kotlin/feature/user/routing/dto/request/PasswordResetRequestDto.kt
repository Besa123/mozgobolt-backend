/*
 * SPDX-License-Identifier: Apache-2.0
 */

// Credential fields are required for inbound request deserialization, not API response serialization.
@file:Suppress("KotlinxSerializationSensitiveField")

package com.mozgobolt.feature.user.routing.dto.request

import com.mozgobolt.core.domain.security.PasswordPolicy
import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import kotlinx.serialization.Serializable

@Serializable
data class PasswordResetRequestDto(
    val email: String,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            if (email.isBlank()) {
                add(ValidationIssue(pointer = "/email", code = ValidationCodes.REQUIRED, detail = "Email is required"))
            }
        }
}

@Serializable
data class PasswordResetValidateRequestDto(
    val token: String,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            if (token.isBlank()) {
                add(ValidationIssue(pointer = "/token", code = ValidationCodes.REQUIRED, detail = "Token is required"))
            }
        }
}

@Serializable
data class PasswordResetConfirmRequestDto(
    val token: String,
    val newPassword: String,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            if (token.isBlank()) {
                add(ValidationIssue(pointer = "/token", code = ValidationCodes.REQUIRED, detail = "Token is required"))
            }
            if (newPassword.isBlank()) {
                add(
                    ValidationIssue(
                        pointer = "/newPassword",
                        code = ValidationCodes.REQUIRED,
                        detail = "New password is required",
                    ),
                )
            } else if (!PasswordPolicy.isValid(newPassword)) {
                val code =
                    if (newPassword.length > PasswordPolicy.MAX_LENGTH) {
                        ValidationCodes.TOO_LONG
                    } else {
                        ValidationCodes.INVALID_FORMAT
                    }
                add(
                    ValidationIssue(
                        pointer = "/newPassword",
                        code = code,
                        detail = "New password must be 15-128 characters and not commonly used",
                    ),
                )
            }
        }
}
