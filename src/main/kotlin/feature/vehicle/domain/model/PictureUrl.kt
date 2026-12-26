/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.domain.model

import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import java.net.IDN
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

private const val MAX_PICTURE_URL_LENGTH = 512
private const val HTTPS_DEFAULT_PORT = 443
private const val MAX_DNS_HOST_LENGTH = 253
private const val MAX_DNS_LABEL_LENGTH = 63
private const val ASCII_PRINTABLE_MIN = 0x21
private const val ASCII_PRINTABLE_MAX = 0x7E
private const val PUNYCODE_PREFIX = "xn--"
private const val PICTURE_URL_POINTER = "/pictureUrl"

private val DNS_LABEL_REGEX = Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?")
private val TLD_ALPHA_REGEX = Regex("[a-z]{2,63}")
private val TLD_PUNYCODE_REGEX = Regex("xn--[a-z0-9-]{2,59}")
private val SELF_PICTURE_ROUTE_REGEX = Regex("^/api/v1/vehicles/[1-9][0-9]*/picture$")

private val RESERVED_HOSTS = setOf("localhost", "metadata.goog")
private val RESERVED_HOST_SUFFIXES =
    listOf(
        ".localhost",
        ".local",
        ".internal",
        ".localdomain",
        ".home.arpa",
        ".lan",
        ".corp",
        ".intranet",
        ".arpa",
        ".onion",
        ".invalid",
        ".alt",
        ".home",
        ".private",
    )

/** Validated vehicle picture URL restricted to either the vehicle's own route or an allowlisted HTTPS origin. */
@JvmInline
value class PictureUrl private constructor(
    val value: String,
) {
    /** Factory and pure validation helpers for [PictureUrl]. */
    companion object {
        /** Returns the canonical backend picture route for [vehicleId]. */
        fun selfRoute(vehicleId: Long): String {
            require(vehicleId > 0L) { "Vehicle ID must be positive" }
            return "/api/v1/vehicles/$vehicleId/picture"
        }

        /** Parses [raw] only when it matches [selfRoute] for [vehicleId]. */
        fun parseSelfRoute(
            raw: String,
            vehicleId: Long,
        ): PictureUrl? {
            val trimmed = raw.trim()
            return if (trimmed == selfRoute(vehicleId)) PictureUrl(trimmed) else null
        }

        /** Parses an external `https://` [raw] URL whose host is in [allowedHosts], or returns `null`. */
        fun parseExternal(
            raw: String,
            allowedHosts: Set<String>,
        ): PictureUrl? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_PICTURE_URL_LENGTH) return null
            val host = extractValidPublicHttpsHost(trimmed) ?: return null
            val normalizedAllowed = allowedHosts.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }
            return if (host in normalizedAllowed) PictureUrl(trimmed) else null
        }

        /**
         * Parses [raw] for an existing vehicle [vehicleId], accepting either [selfRoute] or an
         * external `https://` URL whose host is in [allowedHosts].
         */
        fun parseForVehicle(
            raw: String,
            vehicleId: Long,
            allowedHosts: Set<String>,
        ): PictureUrl? {
            val trimmed = raw.trim()
            if (trimmed == selfRoute(vehicleId)) {
                return PictureUrl(trimmed)
            }
            return parseExternal(trimmed, allowedHosts)
        }

        /**
         * Validates syntactic structure of a request `pictureUrl` without environment host lookup.
         * When [allowSelfRoute] is `true`, relative `/api/v1/vehicles/{id}/picture` paths are accepted.
         */
        fun validateSyntaxIssues(
            pictureUrl: String?,
            allowSelfRoute: Boolean,
        ): List<ValidationIssue> {
            val issue =
                when {
                    pictureUrl == null -> {
                        null
                    }

                    pictureUrl.isBlank() -> {
                        issue(ValidationCodes.INVALID_FORMAT, "pictureUrl must not be blank")
                    }

                    pictureUrl.length > MAX_PICTURE_URL_LENGTH -> {
                        issue(ValidationCodes.TOO_LONG, "pictureUrl must be $MAX_PICTURE_URL_LENGTH characters or less")
                    }

                    allowSelfRoute && SELF_PICTURE_ROUTE_REGEX.matches(pictureUrl) -> {
                        null
                    }

                    extractValidPublicHttpsHost(pictureUrl) == null -> {
                        issue(ValidationCodes.INVALID_FORMAT, "pictureUrl must be a valid public https:// URL")
                    }

                    else -> {
                        null
                    }
                }
            return listOfNotNull(issue)
        }

        /**
         * Validates [pictureUrl] against [allowedHosts] (and [selfRoute] when [vehicleId] is non-null).
         * Returns a [ValidationIssue] when the host or route is not permitted.
         */
        fun validateAllowlistIssue(
            pictureUrl: String?,
            allowedHosts: Set<String>,
            vehicleId: Long? = null,
        ): ValidationIssue? {
            if (pictureUrl == null) return null
            val valid =
                if (vehicleId != null) {
                    parseForVehicle(pictureUrl, vehicleId, allowedHosts) != null
                } else {
                    parseExternal(pictureUrl, allowedHosts) != null
                }
            return if (valid) {
                null
            } else {
                issue(
                    ValidationCodes.INVALID_FORMAT,
                    "pictureUrl host is not in the configured picture allowlist",
                )
            }
        }

        private fun issue(
            code: String,
            detail: String,
        ): ValidationIssue = pictureValidationIssue(code, detail)
    }
}

private fun pictureValidationIssue(
    code: String,
    detail: String,
): ValidationIssue =
    ValidationIssue(
        pointer = PICTURE_URL_POINTER,
        code = code,
        detail = detail,
    )

private fun extractValidPublicHttpsHost(rawUrl: String): String? {
    if (!rawUrl.codePoints().allMatch(::isAllowedPictureUrlCodePoint)) return null
    val parsed = parseUriOrNull(rawUrl) ?: return null
    val host = parsed.host ?: return null
    if (!hasValidHttpsStructure(parsed, host) || !isValidPublicDnsHost(host)) return null
    return host.lowercase(Locale.ROOT)
}

private fun hasValidHttpsStructure(
    parsed: URI,
    host: String,
): Boolean {
    if (!parsed.scheme.equals("https", ignoreCase = true)) return false
    if (parsed.rawUserInfo != null || parsed.rawFragment != null) return false
    val validAuthority = parsed.rawAuthority == host || parsed.rawAuthority == "$host:$HTTPS_DEFAULT_PORT"
    val validPort = parsed.port == -1 || parsed.port == HTTPS_DEFAULT_PORT
    return validAuthority && validPort
}

private fun isAllowedPictureUrlCodePoint(codePoint: Int): Boolean =
    codePoint in ASCII_PRINTABLE_MIN..ASCII_PRINTABLE_MAX && codePoint != '\\'.code

@Suppress("Ssrf") // Syntax-only URI parsing for input validation; no outbound network connection is opened.
private fun parseUriOrNull(rawUrl: String): URI? =
    try {
        URI(rawUrl)
    } catch (_: URISyntaxException) {
        null
    }

private fun isValidPublicDnsHost(host: String): Boolean {
    val normalizedHost = host.lowercase(Locale.ROOT)
    if (normalizedHost.length > MAX_DNS_HOST_LENGTH || isReservedHost(normalizedHost)) return false
    val labels = normalizedHost.split('.')
    if (labels.size < 2 || !labels.all(::isValidDnsLabel)) return false
    val tld = labels.last()
    return TLD_ALPHA_REGEX.matches(tld) || TLD_PUNYCODE_REGEX.matches(tld)
}

private fun isReservedHost(normalizedHost: String): Boolean =
    normalizedHost in RESERVED_HOSTS || RESERVED_HOST_SUFFIXES.any(normalizedHost::endsWith)

private fun isValidDnsLabel(label: String): Boolean {
    if (label.length > MAX_DNS_LABEL_LENGTH || !DNS_LABEL_REGEX.matches(label)) return false
    return !label.startsWith(PUNYCODE_PREFIX) || isValidPunycodeLabel(label)
}

private fun isValidPunycodeLabel(label: String): Boolean {
    val decoded = IDN.toUnicode(label)
    if (decoded == label) return false
    if (!decoded.codePoints().allMatch(::isAllowedUnicodeCodePoint)) return false
    return try {
        IDN.toASCII(decoded, IDN.USE_STD3_ASCII_RULES).equals(label, ignoreCase = true)
    } catch (_: IllegalArgumentException) {
        false
    }
}

private fun isAllowedUnicodeCodePoint(codePoint: Int): Boolean {
    if (Character.isISOControl(codePoint) || Character.isWhitespace(codePoint)) return false
    if (Character.isSpaceChar(codePoint)) return false
    val type = Character.getType(codePoint)
    return type != Character.FORMAT.toInt() && type != Character.SURROGATE.toInt()
}
