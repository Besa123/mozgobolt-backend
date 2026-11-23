/*
 * SPDX-License-Identifier: Apache-2.0
 */

// Credential fields are required for inbound request deserialization, not API response serialization.
@file:Suppress("KotlinxSerializationSensitiveField")

package com.mozgobolt.feature.user.routing.dto.request

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import kotlinx.serialization.Serializable

@Serializable
data class LoginRequestDto(
    val email: String,
    val password: String,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            if (email.isBlank()) {
                add(ValidationIssue(pointer = "/email", code = ValidationCodes.REQUIRED, detail = "Email is required"))
            }
            if (password.isBlank()) {
                add(
                    ValidationIssue(
                        pointer = "/password",
                        code = ValidationCodes.REQUIRED,
                        detail = "Password is required",
                    ),
                )
            }
        }
}
