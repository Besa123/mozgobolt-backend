/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.moderation.routing.dto.request

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.core.domain.validation.validateEmailInputIssues
import com.mozgobolt.feature.moderation.domain.model.ModerationConstraints
import com.mozgobolt.feature.moderation.domain.model.ModerationTargetType
import com.mozgobolt.feature.moderation.domain.model.ModerationTrack
import kotlinx.serialization.Serializable

private val CONTROL_OR_FORMAT_CHARS = Regex("""[\p{Cc}\p{Cf}]""")

@Serializable
data class SubmitContentReportRequestDto(
    val track: String = ModerationTrack.DSA_ART16.name,
    val targetType: String,
    val targetId: Long,
    val reason: String,
    val exactLocation: String,
    val reporterName: String? = null,
    val reporterEmail: String? = null,
    val isGoodFaithConfirmed: Boolean = false,
    val isCsamReport: Boolean = false,
) : ValidatedRequest {
    override fun validateIssues(): List<ValidationIssue> =
        buildList {
            validateEnumIssue(
                raw = track,
                allowed = ModerationTrack.entries.map { entry -> entry.name },
                pointer = "/track",
                fieldName = "track",
            )?.let(::add)
            validateEnumIssue(
                raw = targetType,
                allowed = ModerationTargetType.entries.map { entry -> entry.name },
                pointer = "/targetType",
                fieldName = "targetType",
            )?.let(::add)
            if (targetId <= 0L) {
                add(
                    ValidationIssue(
                        pointer = "/targetId",
                        code = ValidationCodes.OUT_OF_RANGE,
                        detail = "targetId must be greater than zero",
                    ),
                )
            }
            addAll(
                validateRequiredTextIssues(
                    value = reason,
                    pointer = "/reason",
                    fieldName = "reason",
                    maxLength = ModerationConstraints.REASON_MAX_LENGTH,
                ),
            )
            addAll(
                validateRequiredTextIssues(
                    value = exactLocation,
                    pointer = "/exactLocation",
                    fieldName = "exactLocation",
                    maxLength = ModerationConstraints.EXACT_LOCATION_MAX_LENGTH,
                ),
            )
            if (reporterName != null && !isCsamReport) {
                addAll(validateOptionalReporterNameIssues(reporterName))
            }
            if (reporterEmail != null && !isCsamReport) {
                addAll(validateEmailInputIssues(email = reporterEmail, pointer = "/reporterEmail"))
            }
            if (!isGoodFaithConfirmed) {
                add(
                    ValidationIssue(
                        pointer = "/isGoodFaithConfirmed",
                        code = ValidationCodes.REQUIRED,
                        detail = "Good-faith confirmation is required (DSA Art. 16(2)(d))",
                    ),
                )
            }
        }
}

private fun validateEnumIssue(
    raw: String,
    allowed: List<String>,
    pointer: String,
    fieldName: String,
): ValidationIssue? =
    when {
        raw.isBlank() -> {
            ValidationIssue(
                pointer = pointer,
                code = ValidationCodes.REQUIRED,
                detail = "$fieldName is required",
            )
        }

        raw !in allowed -> {
            val acceptedValues = allowed.joinToString()
            ValidationIssue(
                pointer = pointer,
                code = ValidationCodes.INVALID_VALUE,
                detail = "Invalid value; accepted: $acceptedValues",
            )
        }

        else -> {
            null
        }
    }

private fun validateRequiredTextIssues(
    value: String,
    pointer: String,
    fieldName: String,
    maxLength: Int,
): List<ValidationIssue> =
    buildList {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            add(ValidationIssue(pointer = pointer, code = ValidationCodes.REQUIRED, detail = "$fieldName is required"))
        }
        if (trimmed.length > maxLength) {
            add(
                ValidationIssue(
                    pointer = pointer,
                    code = ValidationCodes.TOO_LONG,
                    detail = "$fieldName must be $maxLength characters or less",
                ),
            )
        }
        if (value.contains(CONTROL_OR_FORMAT_CHARS)) {
            add(
                ValidationIssue(
                    pointer = pointer,
                    code = ValidationCodes.INVALID_FORMAT,
                    detail = "$fieldName contains invalid control characters",
                ),
            )
        }
    }

private fun validateOptionalReporterNameIssues(reporterName: String?): List<ValidationIssue> {
    if (reporterName == null) return emptyList()
    val pointer = "/reporterName"
    val trimmed = reporterName.trim()
    return buildList {
        if (trimmed.isEmpty()) {
            add(
                ValidationIssue(
                    pointer = pointer,
                    code = ValidationCodes.INVALID_VALUE,
                    detail = "reporterName must not be blank when provided",
                ),
            )
        }
        if (trimmed.length > ModerationConstraints.REPORTER_NAME_MAX_LENGTH) {
            add(
                ValidationIssue(
                    pointer = pointer,
                    code = ValidationCodes.TOO_LONG,
                    detail =
                        "reporterName must be ${ModerationConstraints.REPORTER_NAME_MAX_LENGTH} characters or less",
                ),
            )
        }
        if (reporterName.contains(CONTROL_OR_FORMAT_CHARS)) {
            add(
                ValidationIssue(
                    pointer = pointer,
                    code = ValidationCodes.INVALID_FORMAT,
                    detail = "reporterName contains invalid control characters",
                ),
            )
        }
    }
}
