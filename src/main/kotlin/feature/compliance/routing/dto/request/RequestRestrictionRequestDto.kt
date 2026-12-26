/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing.dto.request

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.feature.compliance.domain.model.ComplianceConstraints
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import kotlinx.serialization.Serializable

private const val REASON_POINTER = "/reason"
private val CONTROL_OR_FORMAT_CHARS = Regex("""[\p{Cc}\p{Cf}]""")
private val ALLOWED_RESTRICTION_STATES =
    ProcessingRestrictionState.entries
        .filter { state -> state != ProcessingRestrictionState.NONE }
        .map { state -> state.name }
        .toSet()

@Serializable
data class RequestRestrictionRequestDto(
    val state: String,
    val reason: String? = null,
) : ValidatedRequest {
    override fun validateIssues(): List<ValidationIssue> =
        buildList {
            validateStateIssue(state)?.let(::add)
            validateReasonIssue(reason)?.let(::add)
        }
}

private fun validateStateIssue(state: String): ValidationIssue? {
    val allowed = ALLOWED_RESTRICTION_STATES.sorted().joinToString()
    return when {
        state.isBlank() -> {
            ValidationIssue(
                pointer = "/state",
                code = ValidationCodes.REQUIRED,
                detail = "state is required",
            )
        }

        state !in ALLOWED_RESTRICTION_STATES -> {
            ValidationIssue(
                pointer = "/state",
                code = ValidationCodes.INVALID_VALUE,
                detail = "state must be one of $allowed",
            )
        }

        else -> {
            null
        }
    }
}

private fun validateReasonIssue(reason: String?): ValidationIssue? {
    if (reason == null) return null
    val trimmed = reason.trim()
    return when {
        trimmed.isEmpty() -> {
            ValidationIssue(
                pointer = REASON_POINTER,
                code = ValidationCodes.INVALID_VALUE,
                detail = "reason must not be blank when provided",
            )
        }

        trimmed.length > ComplianceConstraints.RESTRICTION_REASON_MAX_LENGTH -> {
            ValidationIssue(
                pointer = REASON_POINTER,
                code = ValidationCodes.TOO_LONG,
                detail =
                    "reason must be ${ComplianceConstraints.RESTRICTION_REASON_MAX_LENGTH} characters or less",
            )
        }

        reason.contains(CONTROL_OR_FORMAT_CHARS) -> {
            ValidationIssue(
                pointer = REASON_POINTER,
                code = ValidationCodes.INVALID_FORMAT,
                detail = "reason contains invalid control characters",
            )
        }

        else -> {
            null
        }
    }
}
