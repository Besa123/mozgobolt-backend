/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing.dto.request

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import kotlinx.serialization.Serializable

private const val TOTP_CODE_LENGTH = 6
private const val TOTP_CODE_POINTER = "/totpCode"

@Serializable
data class MfaConfirmRequestDto(
    val totpCode: String,
) : ValidatedRequest {
    override fun validateIssues(): List<ValidationIssue> {
        val trimmed = totpCode.trim()
        return if (trimmed.isEmpty()) {
            listOf(
                ValidationIssue(
                    pointer = TOTP_CODE_POINTER,
                    code = ValidationCodes.REQUIRED,
                    detail = "TOTP code is required",
                ),
            )
        } else {
            validateTotpCodeFormatIssues(trimmed)
        }
    }

    override fun toString(): String = "MfaConfirmRequestDto(totpCode=<redacted>)"
}

internal fun validateTotpCodeFormatIssues(trimmedTotpCode: String): List<ValidationIssue> =
    if (trimmedTotpCode.length != TOTP_CODE_LENGTH || !trimmedTotpCode.all { ch -> ch in '0'..'9' }) {
        listOf(
            ValidationIssue(
                pointer = TOTP_CODE_POINTER,
                code = ValidationCodes.INVALID_FORMAT,
                detail = "TOTP code must be a 6-digit numeric code",
            ),
        )
    } else {
        emptyList()
    }
