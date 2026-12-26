/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules

import com.mozgobolt.core.data.validator.StandardEmailValidator
import java.net.URI
import java.util.Locale

private const val MAX_VEHICLE_ACCESS_AUDIT_LOG_RETENTION_DAYS = 180
private val legalEmailValidator = StandardEmailValidator()

/** Splits the comma-separated DSA accepted languages into trimmed, non-blank language codes. */
fun AppConfig.Legal.acceptedLanguages(): List<String> =
    dsaAcceptedLanguages
        .split(',')
        .map { it.trim() }
        .filter { it.isNotBlank() }

internal fun AppConfig.Legal.validateProduction() {
    listOf(
        "LEGAL_PROVIDER_NAME" to providerName,
        "LEGAL_SEAT_ADDRESS" to seatAddress,
        "LEGAL_REGISTRATION_COURT" to registrationCourt,
        "LEGAL_REGISTRATION_NUMBER" to registrationNumber,
        "LEGAL_TAX_NUMBER" to taxNumber,
        "LEGAL_HOSTING_PROVIDER_NAME" to hostingProviderName,
        "LEGAL_HOSTING_PROVIDER_ADDRESS" to hostingProviderAddress,
    ).forEach { (envName, value) ->
        requireNonPlaceholderLegalValue(envName, value)
    }

    listOf(
        "LEGAL_CONTACT_EMAIL" to contactEmail,
        "LEGAL_HOSTING_PROVIDER_EMAIL" to hostingProviderEmail,
        "LEGAL_DSA_AUTHORITY_CONTACT_EMAIL" to dsaAuthorityContactEmail,
        "LEGAL_DSA_USER_CONTACT_EMAIL" to dsaUserContactEmail,
    ).forEach { (envName, email) ->
        requireValidLegalEmail(envName, email)
    }

    requireValidLegalUrl("LEGAL_DSA_USER_CONTACT_URL", dsaUserContactUrl)

    requireNonPlaceholderLegalValue("LEGAL_DSA_ACCEPTED_LANGUAGES", dsaAcceptedLanguages)
    require(acceptedLanguages().isNotEmpty()) {
        "LEGAL_DSA_ACCEPTED_LANGUAGES must contain at least one language code in production"
    }
}

private fun requireNonPlaceholderLegalValue(
    envName: String,
    value: String,
) {
    require(value.isNotBlank()) {
        "$envName must not be blank in production"
    }
    val hasTodoPlaceholder =
        value.contains("todo(", ignoreCase = true) ||
            value.contains("todo:", ignoreCase = true)
    require(!hasTodoPlaceholder) {
        "$envName must not contain a TODO placeholder in production"
    }
}

private fun requireValidLegalEmail(
    envName: String,
    email: String,
) {
    requireNonPlaceholderLegalValue(envName, email)
    val normalized = legalEmailValidator.normalize(email)
    require(legalEmailValidator.isValid(normalized)) {
        "$envName must be a valid email address in production"
    }
    val domain = normalized.substringAfter('@')
    require(!domain.isReservedInvalidHost()) {
        "$envName must not use a .invalid domain in production"
    }
}

private fun requireValidLegalUrl(
    envName: String,
    url: String,
) {
    requireNonPlaceholderLegalValue(envName, url)
    require(isStrictHttpsUrl(url)) {
        "$envName must be an absolute HTTPS URL without credentials, query, or fragment in production"
    }
    val rawHost = URI.create(url).host.orEmpty()
    val host = rawHost.trim().lowercase(Locale.ROOT)
    require(!host.isReservedInvalidHost()) {
        "$envName must not use a .invalid host in production"
    }
}

internal fun isStrictHttpsUrl(rawUrl: String): Boolean {
    if (rawUrl.isBlank()) return false
    val uri = parseUriOrNull(rawUrl) ?: return false
    val isHttpsWithHost = uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()
    val hasNoExtras = uri.userInfo == null && uri.query == null && uri.fragment == null
    return isHttpsWithHost && hasNoExtras
}

internal fun parseUriOrNull(rawUrl: String): URI? =
    try {
        URI.create(rawUrl)
    } catch (_: IllegalArgumentException) {
        null
    }

private fun String.isReservedInvalidHost(): Boolean {
    val normalized = trimEnd('.')
    return normalized == "invalid" || normalized.endsWith(".invalid")
}

internal fun AppConfig.Sentry.validateProduction() {
    if (dsn.isBlank()) return
    val host = parseHttpsHostOrEmpty(dsn)
    val isEeaHost =
        host == "eu.sentry.io" ||
            host.endsWith(".ingest.de.sentry.io") ||
            host.endsWith(".ingest.eu.sentry.io")
    require(host.isNotBlank() && isEeaHost) {
        "SENTRY_DSN must use an HTTPS EEA ingest host (eu.sentry.io, .ingest.de.sentry.io, or " +
            ".ingest.eu.sentry.io) in production"
    }
}

private fun parseHttpsHostOrEmpty(rawUrl: String): String {
    val uri =
        try {
            URI.create(rawUrl.trim())
        } catch (_: IllegalArgumentException) {
            return ""
        }
    if (!uri.scheme.equals("https", ignoreCase = true)) return ""
    return uri.host?.run { trim().lowercase(Locale.ROOT) }.orEmpty()
}

internal fun AppConfig.Retention.validate() {
    require(syncEventsRetentionDays > 0) {
        "RETENTION_SYNC_EVENTS_DAYS must be greater than zero"
    }
    require(proximityNotificationsRetentionDays > 0) {
        "RETENTION_PROXIMITY_NOTIFICATIONS_DAYS must be greater than zero"
    }
    require(securityAuditLogRetentionDays > 0) {
        "RETENTION_SECURITY_AUDIT_LOG_DAYS must be greater than zero"
    }
    require(vehicleLocationsRetentionHours > 0) {
        "RETENTION_VEHICLE_LOCATIONS_HOURS must be greater than zero"
    }
    require(vehicleAccessAuditLogRetentionDays in 1..MAX_VEHICLE_ACCESS_AUDIT_LOG_RETENTION_DAYS) {
        "RETENTION_VEHICLE_ACCESS_AUDIT_LOG_DAYS must be between 1 and " +
            "$MAX_VEHICLE_ACCESS_AUDIT_LOG_RETENTION_DAYS"
    }
    require(deviceInstallationIdleDays > 0) {
        "RETENTION_DEVICE_INSTALLATION_IDLE_DAYS must be greater than zero"
    }
}
