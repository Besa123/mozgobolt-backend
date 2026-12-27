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

private const val TOTP_CODE_LENGTH = 6
private const val MAX_RECOVERY_CODE_LENGTH = 32

@Serializable
data class LoginRequestDto(
    val email: String,
    val password: String,
    val totpCode: String? = null,
    val recoveryCode: String? = null,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            addAll(validateEmailInputIssues(email = email, pointer = "/email"))
            addAll(validatePasswordIssues(password))
            addAll(validateMfaSecondFactorIssues(totpCode = totpCode, recoveryCode = recoveryCode))
        }

    override fun toString(): String = "LoginRequestDto(REDACTED)"
}

private fun validatePasswordIssues(password: String): List<ValidationIssue> =
    when {
        password.isBlank() -> {
            listOf(
                ValidationIssue(
                    pointer = "/password",
                    code = ValidationCodes.REQUIRED,
                    detail = "Password is required",
                ),
            )
        }

        password.length > PasswordPolicy.MAX_LENGTH ||
            PasswordPolicy.normalize(password).length > PasswordPolicy.MAX_LENGTH -> {
            listOf(
                ValidationIssue(
                    pointer = "/password",
                    code = ValidationCodes.TOO_LONG,
                    detail = "Password must be ${PasswordPolicy.MAX_LENGTH} characters or less",
                ),
            )
        }

        else -> {
            emptyList()
        }
    }

private fun validateMfaSecondFactorIssues(
    totpCode: String?,
    recoveryCode: String?,
): List<ValidationIssue> {
    val issues = mutableListOf<ValidationIssue>()
    if (totpCode != null && recoveryCode != null) {
        issues.add(
            ValidationIssue(
                pointer = "/totpCode",
                code = ValidationCodes.INVALID_VALUE,
                detail = "Provide either totpCode or recoveryCode, not both",
            ),
        )
    }
    val isInvalidTotp = totpCode != null && !isValidSixDigitTotp(totpCode)
    if (isInvalidTotp) {
        issues.add(
            ValidationIssue(
                pointer = "/totpCode",
                code = ValidationCodes.INVALID_FORMAT,
                detail = "TOTP code must be exactly $TOTP_CODE_LENGTH digits",
            ),
        )
    }
    val isInvalidRecovery = recoveryCode != null && !isValidRecoveryCodeInput(recoveryCode)
    if (isInvalidRecovery) {
        issues.add(
            ValidationIssue(
                pointer = "/recoveryCode",
                code = ValidationCodes.INVALID_FORMAT,
                detail = "Recovery code must be between 1 and $MAX_RECOVERY_CODE_LENGTH characters",
            ),
        )
    }
    return issues
}

private fun isValidSixDigitTotp(code: String): Boolean = code.length == TOTP_CODE_LENGTH && code.all { it in '0'..'9' }

private fun isValidRecoveryCodeInput(code: String): Boolean =
    code.isNotBlank() && code.length <= MAX_RECOVERY_CODE_LENGTH
