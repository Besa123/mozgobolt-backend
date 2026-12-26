/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing.dto.request

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.core.utility.functions.runSyncCatching
import com.mozgobolt.feature.compliance.domain.model.ComplianceConstraints
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import kotlinx.serialization.Serializable
import java.time.Instant

private val CONTROL_OR_FORMAT_CHARS = Regex("""[\p{Cc}\p{Cf}]""")

@Serializable
data class RecordConsentRequestDto(
    val purpose: String,
    val legalDocumentVersionId: Long,
    val uiSurface: String,
    val method: String,
    val expiresAt: String? = null,
) : ValidatedRequest {
    override fun validateIssues(): List<ValidationIssue> =
        buildList {
            validatePurposeIssue(purpose)?.let(::add)
            if (legalDocumentVersionId <= 0L) {
                add(
                    ValidationIssue(
                        pointer = "/legalDocumentVersionId",
                        code = ValidationCodes.OUT_OF_RANGE,
                        detail = "legalDocumentVersionId must be greater than zero",
                    ),
                )
            }
            addAll(
                validateBoundedTextField(
                    value = uiSurface,
                    pointer = "/uiSurface",
                    fieldName = "uiSurface",
                    maxLength = ComplianceConstraints.UI_SURFACE_MAX_LENGTH,
                ),
            )
            addAll(
                validateBoundedTextField(
                    value = method,
                    pointer = "/method",
                    fieldName = "method",
                    maxLength = ComplianceConstraints.METHOD_MAX_LENGTH,
                ),
            )
            validateExpiresAtIssue(expiresAt)?.let(::add)
        }
}

private fun validatePurposeIssue(purpose: String): ValidationIssue? {
    val allowedPurposes = ConsentPurpose.entries.joinToString { it.name }
    return when {
        purpose.isBlank() -> {
            ValidationIssue(
                pointer = "/purpose",
                code = ValidationCodes.REQUIRED,
                detail = "Consent purpose is required",
            )
        }

        ConsentPurpose.entries.none { it.name == purpose } -> {
            ValidationIssue(
                pointer = "/purpose",
                code = ValidationCodes.INVALID_VALUE,
                detail = "Consent purpose must be one of $allowedPurposes",
            )
        }

        else -> {
            null
        }
    }
}

private fun validateBoundedTextField(
    value: String,
    pointer: String,
    fieldName: String,
    maxLength: Int,
): List<ValidationIssue> =
    buildList {
        if (value.isBlank()) {
            add(ValidationIssue(pointer = pointer, code = ValidationCodes.REQUIRED, detail = "$fieldName is required"))
        }
        if (value.length > maxLength) {
            add(
                ValidationIssue(
                    pointer = pointer,
                    code = ValidationCodes.TOO_LONG,
                    detail = "$fieldName must be $maxLength characters or less",
                ),
            )
        }
        if (value.trim() != value) {
            add(
                ValidationIssue(
                    pointer = pointer,
                    code = ValidationCodes.INVALID_FORMAT,
                    detail = "$fieldName must not have leading/trailing spaces",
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

private fun validateExpiresAtIssue(expiresAt: String?): ValidationIssue? {
    if (expiresAt == null) return null
    val parsed =
        expiresAt.takeIf { it.isNotBlank() }?.let { raw ->
            runSyncCatching { Instant.parse(raw) } as? AppResult.Success
        }
    return if (parsed == null) {
        ValidationIssue(
            pointer = "/expiresAt",
            code = ValidationCodes.INVALID_FORMAT,
            detail = "expiresAt must be a valid ISO-8601 UTC timestamp",
        )
    } else {
        null
    }
}
