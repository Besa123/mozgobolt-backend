/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.security

import java.text.Normalizer
import java.util.Locale

/** Password length, common-password, and context-term restrictions applied during registration and resets. */
object PasswordPolicy {
    /** Minimum accepted password length. */
    const val MIN_LENGTH = 15

    /** Maximum accepted password length. */
    const val MAX_LENGTH = 128

    private const val MIN_CONTEXT_TOKEN_LENGTH = 4
    private const val BRAND_CONTEXT_TERM = "mozgobolt"
    private val CONTEXT_TOKEN_DELIMITER = Regex("""[\s\p{P}]+""")

    private val blockedCommonPasswords =
        setOf(
            "password1234567",
            "password12345678",
            "password123456789",
            "qwertyuiopasdfg",
            "qwertyuiopasdfgh",
            "qwerty123456789",
            "letmein12345678",
            "welcome12345678",
            "admin1234567890",
            "iloveyou12345678",
            "123456789012345",
            "1234567890123456",
            "111111111111111",
            "000000000000000",
            "abcdefghijklmno",
            "abcdefghijklmnop",
        )

    /** Normalizes passwords using Unicode NFKC before validation and KDF hashing. */
    fun normalize(password: String): String = Normalizer.normalize(password, Normalizer.Form.NFKC)

    /** Reports whether [password] meets the length limits and is not on the blocked list. */
    fun isValid(password: String): Boolean {
        val normalized = normalize(password)
        return normalized.length in MIN_LENGTH..MAX_LENGTH &&
            normalized.lowercase(Locale.ROOT) !in blockedCommonPasswords
    }

    /**
     * Reports whether the NFKC-normalized lowercase [password] contains the service name,
     * the account [email] (or its local part when at least 4 characters), or a 4+ character
     * whitespace/punctuation-delimited [displayName] token.
     */
    fun containsContextTerm(
        password: String,
        email: String? = null,
        displayName: String? = null,
    ): Boolean {
        val normalizedPassword = normalize(password).lowercase(Locale.ROOT)
        val hasEmailTerm = email != null && emailContextTerms(email).any { it in normalizedPassword }
        val hasNameTerm =
            displayName != null && displayNameContextTerms(displayName).any { it in normalizedPassword }
        return BRAND_CONTEXT_TERM in normalizedPassword || hasEmailTerm || hasNameTerm
    }

    private fun emailContextTerms(email: String): List<String> {
        val normalizedEmail = normalize(email).trim().lowercase(Locale.ROOT)
        if (normalizedEmail.isEmpty()) return emptyList()
        val localPart = normalizedEmail.substringBefore('@', missingDelimiterValue = "")
        return if (localPart.length >= MIN_CONTEXT_TOKEN_LENGTH) {
            listOf(normalizedEmail, localPart)
        } else {
            listOf(normalizedEmail)
        }
    }

    private fun displayNameContextTerms(displayName: String): List<String> =
        normalize(displayName)
            .lowercase(Locale.ROOT)
            .split(CONTEXT_TOKEN_DELIMITER)
            .filter { token -> token.length >= MIN_CONTEXT_TOKEN_LENGTH }
}
