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

@Suppress("HardcodedCredentials") // RFC 6901 JSON Pointer path for request validation, not a credential.
private const val CURRENT_CREDENTIAL_POINTER = "/currentPassword"

@Serializable
data class MfaSetupRequestDto(
    val currentPassword: String,
) : ValidatedRequest {
    override fun validateIssues(): List<ValidationIssue> = validateCurrentPasswordIssues(currentPassword)

    override fun toString(): String = "MfaSetupRequestDto(currentPassword=<redacted>)"
}

internal fun validateCurrentPasswordIssues(currentPassword: String): List<ValidationIssue> =
    buildList {
        if (currentPassword.isEmpty()) {
            add(
                ValidationIssue(
                    pointer = CURRENT_CREDENTIAL_POINTER,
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
                    pointer = CURRENT_CREDENTIAL_POINTER,
                    code = ValidationCodes.TOO_LONG,
                    detail = "Current password is too long",
                ),
            )
        }
    }
