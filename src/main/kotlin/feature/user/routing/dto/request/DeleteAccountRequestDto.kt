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
data class DeleteAccountRequestDto(
    val currentPassword: String,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            if (currentPassword.isEmpty()) {
                add(
                    ValidationIssue(
                        pointer = "/currentPassword",
                        code = ValidationCodes.REQUIRED,
                        detail = "Current password is required",
                    ),
                )
            }
            if (
                currentPassword.length > PasswordPolicy.MAX_LENGTH ||
                PasswordPolicy.normalize(currentPassword).length > PasswordPolicy.MAX_LENGTH
            ) {
                add(
                    ValidationIssue(
                        pointer = "/currentPassword",
                        code = ValidationCodes.TOO_LONG,
                        detail = "Current password is too long",
                    ),
                )
            }
        }
}
