/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.validator

import com.mozgobolt.core.domain.validation.EMAIL_MAX_LENGTH
import com.mozgobolt.core.domain.validation.EmailValidator
import java.util.Locale

class StandardEmailValidator : EmailValidator {
    override fun normalize(email: String): String = email.trim().lowercase(Locale.ROOT)

    override fun isValid(email: String): Boolean {
        val normalized = normalize(email)

        if (normalized.length > EMAIL_MAX_LENGTH) return false
        if (!EMAIL_REGEX.matches(normalized)) return false

        val domain = normalized.substringAfter("@")
        return domainSuffixes(domain).none { suffix -> suffix in disposableDomains }
    }

    companion object {
        private const val EMAIL_PATTERN =
            """^[a-z0-9]([a-z0-9._%+\-]*[a-z0-9])?@[a-z0-9]([a-z0-9\-]*[a-z0-9])?""" +
                """(\.[a-z0-9]([a-z0-9\-]*[a-z0-9])?)*\.[a-z]{2,}$"""

        @Suppress("RegexInjection")
        private val EMAIL_REGEX = Regex(EMAIL_PATTERN)

        private val disposableDomains: Set<String> by lazy {
            val resource =
                StandardEmailValidator::class.java.classLoader
                    .getResourceAsStream("disposable-email-domains.txt")
                    ?: error("disposable-email-domains.txt not found in resources")

            resource.bufferedReader().use { reader ->
                reader
                    .lineSequence()
                    .map { it.trim().lowercase(Locale.ROOT) }
                    .filter { it.isNotBlank() }
                    .toHashSet()
            }
        }

        internal fun domainSuffixes(domain: String): Sequence<String> =
            generateSequence(domain) { current ->
                val dotIndex = current.indexOf('.')
                if (dotIndex < 0) {
                    null
                } else {
                    current.substring(dotIndex + 1).takeIf { '.' in it }
                }
            }
    }
}
