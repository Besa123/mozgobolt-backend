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
import com.mozgobolt.core.domain.validation.validateEmailInputIssues
import kotlinx.serialization.Serializable

@Serializable
data class LoginRequestDto(
    val email: String,
    val password: String,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            addAll(validateEmailInputIssues(email = email, pointer = "/email"))
            if (password.isBlank()) {
                add(
                    ValidationIssue(
                        pointer = "/password",
                        code = ValidationCodes.REQUIRED,
                        detail = "Password is required",
                    ),
                )
            } else if (
                password.length > PasswordPolicy.MAX_LENGTH ||
                PasswordPolicy.normalize(password).length > PasswordPolicy.MAX_LENGTH
            ) {
                add(
                    ValidationIssue(
                        pointer = "/password",
                        code = ValidationCodes.TOO_LONG,
                        detail = "Password must be ${PasswordPolicy.MAX_LENGTH} characters or less",
                    ),
                )
            }
        }
}
