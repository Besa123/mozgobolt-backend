/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.validation

import java.text.Normalizer

// Also rejects C0/C1 control characters (\p{Cc}, including NUL \u0000) and Unicode Format / BiDi
// override & zero-width spoofing characters (\p{Cf}, e.g. U+202E, U+2066-U+2069, U+200B/U+200D):
// Postgres text/varchar cannot hold embedded NUL bytes, and invisible/BiDi controls spoof labels.
private val INVALID_CHARACTERS = Regex("""[<>"'&;\p{Cc}\p{Cf}]""")

/** Maximum accepted display-name length. */
const val DISPLAY_NAME_MAX_LENGTH = 100

/** Returns validation messages for [name] under the supplied length and character rules. */
fun validateDisplayName(
    name: String,
    maxLength: Int,
    fieldLabel: String = "Name",
): List<String> =
    validateDisplayNameIssues(
        name = name,
        maxLength = maxLength,
        pointer = "",
        fieldLabel = fieldLabel,
    ).map { it.detail }

/** Returns structured validation issues for [name] at RFC 6901 [pointer]. */
fun validateDisplayNameIssues(
    name: String,
    maxLength: Int,
    pointer: String,
    fieldLabel: String = "Name",
): List<ValidationIssue> =
    buildList {
        if (name.isBlank()) {
            add(ValidationIssue(pointer = pointer, code = ValidationCodes.REQUIRED, detail = "$fieldLabel is required"))
        }
        if (name.length > maxLength) {
            add(
                ValidationIssue(
                    pointer = pointer,
                    code = ValidationCodes.TOO_LONG,
                    detail = "$fieldLabel must be $maxLength characters or less",
                ),
            )
        }
        if (name.trim() != name) {
            add(
                ValidationIssue(
                    pointer = pointer,
                    code = ValidationCodes.INVALID_FORMAT,
                    detail = "$fieldLabel must not have leading/trailing spaces",
                ),
            )
        }
        if (containsInvalidCharacters(name, maxLength)) {
            add(
                ValidationIssue(
                    pointer = pointer,
                    code = ValidationCodes.INVALID_FORMAT,
                    detail = "$fieldLabel contains invalid characters",
                ),
            )
        }
    }

private fun containsInvalidCharacters(
    raw: String,
    maxLength: Int,
): Boolean {
    if (raw.contains(INVALID_CHARACTERS)) return true
    if (raw.length > maxLength) return false
    val normalized = Normalizer.normalize(raw, Normalizer.Form.NFC)
    return normalized.contains(INVALID_CHARACTERS)
}
