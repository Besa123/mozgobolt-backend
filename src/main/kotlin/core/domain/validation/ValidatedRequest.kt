/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.validation

/** Request body contract for DTOs that validate themselves before a route handler runs. */
interface ValidatedRequest {
    /** Returns validation messages, or an empty list when the request is valid. */
    fun validate(): List<String> = validateIssues().map { it.detail }

    /** Returns structured validation issues with RFC 6901 JSON pointers and machine codes. */
    fun validateIssues(): List<ValidationIssue>
}

/**
 * Structured validation failure for a request field or item.
 *
 * @property pointer RFC 6901 JSON Pointer addressing the invalid field (or empty string for root).
 * @property code Stable machine-readable validation code from [ValidationCodes].
 * @property detail Human-readable explanation of the validation failure.
 */
data class ValidationIssue(
    val pointer: String,
    val code: String,
    val detail: String,
)

/** Standard machine-readable field validation codes emitted inside problem responses. */
object ValidationCodes {
    /** Field is missing, empty, or blank when required. */
    const val REQUIRED = "REQUIRED"

    /** Field value does not match the expected syntax or format. */
    const val INVALID_FORMAT = "INVALID_FORMAT"

    /** Numeric or collection-size value falls outside the permitted bounds. */
    const val OUT_OF_RANGE = "OUT_OF_RANGE"

    /** String value exceeds its maximum permitted length. */
    const val TOO_LONG = "TOO_LONG"

    /** Field value is invalid or inconsistent with another field. */
    const val INVALID_VALUE = "INVALID_VALUE"
}
