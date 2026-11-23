/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.validation

// Facebook's own real limit for a page/profile username.

/** Maximum accepted Messenger username length. */
const val MESSENGER_USERNAME_MAX_LENGTH = 50
private const val MESSENGER_USERNAME_MIN_LENGTH = 5

// Letters/digits throughout; a period is allowed anywhere except leading, trailing, or doubled —
// the negative lookahead rejects ".." without needing three separate checks.
private val MESSENGER_USERNAME_PATTERN = Regex("^[a-zA-Z0-9](?:[a-zA-Z0-9]|\\.(?!\\.))*[a-zA-Z0-9]$")

/**
 * Format-only validation — there's no official, free way to confirm a username actually resolves
 * to a real Messenger account without Meta's paid Business API, which is out of scope. This just
 * rejects strings that couldn't possibly be a valid Facebook username.
 */
fun validateMessengerUsername(username: String?): List<String> =
    validateMessengerUsernameIssues(username = username, pointer = "").map { it.detail }

/** Returns structured validation issues for an optional Messenger [username] at [pointer]. */
fun validateMessengerUsernameIssues(
    username: String?,
    pointer: String = "/messengerUsername",
): List<ValidationIssue> {
    if (username == null) return emptyList()
    val lengthDetail =
        "Messenger username must be between $MESSENGER_USERNAME_MIN_LENGTH and " +
            "$MESSENGER_USERNAME_MAX_LENGTH characters"
    val issue =
        when {
            username.isBlank() -> {
                ValidationIssue(
                    pointer = pointer,
                    code = ValidationCodes.INVALID_FORMAT,
                    detail = "Messenger username must not be blank if provided",
                )
            }

            username.length > MESSENGER_USERNAME_MAX_LENGTH -> {
                ValidationIssue(pointer = pointer, code = ValidationCodes.TOO_LONG, detail = lengthDetail)
            }

            username.length < MESSENGER_USERNAME_MIN_LENGTH -> {
                ValidationIssue(pointer = pointer, code = ValidationCodes.OUT_OF_RANGE, detail = lengthDetail)
            }

            !MESSENGER_USERNAME_PATTERN.matches(username) -> {
                ValidationIssue(
                    pointer = pointer,
                    code = ValidationCodes.INVALID_FORMAT,
                    detail =
                        "Messenger username may only contain letters, digits, and single periods " +
                            "(not leading/trailing/doubled)",
                )
            }

            else -> {
                null
            }
        }
    return listOfNotNull(issue)
}
