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

private const val RECOVERY_CODE_MAX_LENGTH = 32
private const val RECOVERY_CODE_POINTER = "/recoveryCode"

@Serializable
data class MfaDisableRequestDto(
    val currentPassword: String,
    val totpCode: String? = null,
    val recoveryCode: String? = null,
) : ValidatedRequest {
    override fun validateIssues(): List<ValidationIssue> =
        buildList {
            addAll(validateCurrentPasswordIssues(currentPassword))
            val cleanTotp = totpCode?.run { trim().takeIf(String::isNotEmpty) }
            val cleanRecovery = recoveryCode?.run { trim().takeIf(String::isNotEmpty) }
            when {
                cleanTotp == null && cleanRecovery == null -> {
                    add(
                        ValidationIssue(
                            pointer = "",
                            code = ValidationCodes.REQUIRED,
                            detail = "Either totpCode or recoveryCode is required",
                        ),
                    )
                }

                cleanTotp != null && cleanRecovery != null -> {
                    add(
                        ValidationIssue(
                            pointer = "",
                            code = ValidationCodes.INVALID_VALUE,
                            detail = "Provide either totpCode or recoveryCode, not both",
                        ),
                    )
                }

                cleanTotp != null -> {
                    addAll(validateTotpCodeFormatIssues(cleanTotp))
                }

                cleanRecovery != null -> {
                    addAll(validateRecoveryCodeIssues(cleanRecovery))
                }
            }
        }

    override fun toString(): String =
        "MfaDisableRequestDto(currentPassword=<redacted>, totpCode=<redacted>, recoveryCode=<redacted>)"
}

private fun validateRecoveryCodeIssues(cleanRecoveryCode: String): List<ValidationIssue> =
    when {
        cleanRecoveryCode.length > RECOVERY_CODE_MAX_LENGTH -> {
            listOf(
                ValidationIssue(
                    pointer = RECOVERY_CODE_POINTER,
                    code = ValidationCodes.TOO_LONG,
                    detail = "Recovery code is too long",
                ),
            )
        }

        cleanRecoveryCode.all { ch -> ch == '-' || ch.isWhitespace() } -> {
            listOf(
                ValidationIssue(
                    pointer = RECOVERY_CODE_POINTER,
                    code = ValidationCodes.INVALID_FORMAT,
                    detail = "Recovery code format is invalid",
                ),
            )
        }

        else -> {
            emptyList()
        }
    }
