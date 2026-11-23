/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing.dto.request

import com.mozgobolt.core.domain.validation.DISPLAY_NAME_MAX_LENGTH
import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.core.domain.validation.validateDisplayNameIssues
import com.mozgobolt.feature.vehicle.domain.model.VehicleConstraints
import kotlinx.serialization.Serializable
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

private val DNS_LABEL_REGEX = Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?")
private val TLD_ALPHA_REGEX = Regex("[a-z]{2,63}")
private val TLD_PUNYCODE_REGEX = Regex("xn--[a-z0-9-]{2,59}")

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

@Serializable
data class CreateVehicleRequestDto(
    val label: String,
    val licensePlate: String,
    val pictureUrl: String? = null,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            addAll(
                validateDisplayNameIssues(
                    name = label,
                    maxLength = DISPLAY_NAME_MAX_LENGTH,
                    pointer = "/label",
                    fieldLabel = "Vehicle label",
                ),
            )
            addAll(validateLicensePlateIssues(licensePlate))
            addAll(validatePictureUrlIssues(pictureUrl))
        }
}

private const val PICTURE_URL_POINTER = "/pictureUrl"

internal fun validatePictureUrlIssues(pictureUrl: String?): List<ValidationIssue> =
    when {
        pictureUrl == null -> {
            emptyList()
        }

        pictureUrl.isBlank() -> {
            listOf(
                ValidationIssue(
                    pointer = PICTURE_URL_POINTER,
                    code = ValidationCodes.INVALID_FORMAT,
                    detail = "pictureUrl must not be blank",
                ),
            )
        }

        pictureUrl.length > MAX_PICTURE_URL_LENGTH -> {
            listOf(
                ValidationIssue(
                    pointer = PICTURE_URL_POINTER,
                    code = ValidationCodes.TOO_LONG,
                    detail = "pictureUrl must be $MAX_PICTURE_URL_LENGTH characters or less",
                ),
            )
        }

        !isValidPublicHttpsUrl(pictureUrl) -> {
            listOf(
                ValidationIssue(
                    pointer = PICTURE_URL_POINTER,
                    code = ValidationCodes.INVALID_FORMAT,
                    detail = "pictureUrl must be a valid public https:// URL",
                ),
            )
        }

        else -> {
            emptyList()
        }
    }

private fun isValidPublicHttpsUrl(rawUrl: String): Boolean {
    if (!rawUrl.codePoints().allMatch(::isAllowedPictureUrlCodePoint)) return false
    val parsed = parseUriOrNull(rawUrl) ?: return false
    return parsed.host?.let { host ->
        hasValidHttpsStructure(parsed, host) && isValidPublicDnsHost(host)
    } ?: false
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

internal fun validateLicensePlateIssues(licensePlate: String): List<ValidationIssue> =
    buildList {
        if (licensePlate.isBlank()) {
            add(
                ValidationIssue(
                    pointer = "/licensePlate",
                    code = ValidationCodes.REQUIRED,
                    detail = "License plate is required",
                ),
            )
        }
        if (licensePlate.length > VehicleConstraints.LICENSE_PLATE_MAX_LENGTH) {
            add(
                ValidationIssue(
                    pointer = "/licensePlate",
                    code = ValidationCodes.TOO_LONG,
                    detail = "License plate must be ${VehicleConstraints.LICENSE_PLATE_MAX_LENGTH} characters or less",
                ),
            )
        }
    }
