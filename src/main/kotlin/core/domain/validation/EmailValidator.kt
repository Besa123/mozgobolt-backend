/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.validation

/** RFC 5321 maximum accepted email address length. */
const val EMAIL_MAX_LENGTH = 254

private val CONTROL_OR_FORMAT_CHARS = Regex("""[\p{Cc}\p{Cf}]""")

/** Normalizes email addresses and checks whether they meet the accepted format. */
interface EmailValidator {
    /** Returns the canonical form used for account lookup and uniqueness. */
    fun normalize(email: String): String

    /** Reports whether [email] satisfies the accepted address format. */
    fun isValid(email: String): Boolean
}

/**
 * Validates raw email request input before any database or password-hashing work:
 * rejects blank values, over-length strings, and control/format characters (`\p{Cc}`, `\p{Cf}`,
 * including NUL `\u0000`).
 */
fun validateEmailInputIssues(
    email: String,
    pointer: String = "/email",
): List<ValidationIssue> =
    if (email.isBlank()) {
        listOf(ValidationIssue(pointer = pointer, code = ValidationCodes.REQUIRED, detail = "Email is required"))
    } else {
        buildList {
            if (email.length > EMAIL_MAX_LENGTH) {
                add(
                    ValidationIssue(
                        pointer = pointer,
                        code = ValidationCodes.TOO_LONG,
                        detail = "Email must be $EMAIL_MAX_LENGTH characters or less",
                    ),
                )
            }
            if (CONTROL_OR_FORMAT_CHARS.containsMatchIn(email)) {
                add(
                    ValidationIssue(
                        pointer = pointer,
                        code = ValidationCodes.INVALID_FORMAT,
                        detail = "Email contains invalid characters",
                    ),
                )
            }
        }
    }
