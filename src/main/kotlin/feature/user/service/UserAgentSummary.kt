/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

private const val MAX_USER_AGENT_SUMMARY_LENGTH = 120

/**
 * Parses a raw `User-Agent` header into a compact, non-PII client/OS summary (`<= 120` chars,
 * no control characters, never echoing raw version/device fingerprints).
 */
internal fun parseUserAgentSummary(rawUserAgent: String?): String? {
    val cleaned = rawUserAgent?.run { filterNot(Char::isISOControl).trim() }.orEmpty()
    if (cleaned.isEmpty()) return null
    val lower = cleaned.lowercase()
    val client = detectClientName(lower)
    val os = detectOsName(lower)
    val summary =
        when {
            client != null && os != null -> "$client on $os"
            client != null -> client
            os != null -> "Client on $os"
            else -> "Unknown Client"
        }
    return summary.take(MAX_USER_AGENT_SUMMARY_LENGTH)
}

private fun detectClientName(lower: String): String? =
    when {
        "mozgobolt" in lower -> "MozgoBolt App"
        "edg/" in lower || "edge/" in lower -> "Edge"
        "opr/" in lower || "opera" in lower -> "Opera"
        "firefox/" in lower || "fxios/" in lower -> "Firefox"
        "crios/" in lower || ("chrome/" in lower && "chromium" !in lower) -> "Chrome"
        "safari/" in lower && "chrome/" !in lower && "chromium" !in lower -> "Safari"
        "okhttp/" in lower || "ktor" in lower || "dalvik/" in lower -> "Mobile App"
        "curl/" in lower -> "curl"
        else -> null
    }

private fun detectOsName(lower: String): String? =
    when {
        "android" in lower -> "Android"
        "iphone" in lower || "ipad" in lower || "ios" in lower -> "iOS"
        "mac os x" in lower || "macintosh" in lower -> "macOS"
        "windows" in lower -> "Windows"
        "linux" in lower -> "Linux"
        else -> null
    }
