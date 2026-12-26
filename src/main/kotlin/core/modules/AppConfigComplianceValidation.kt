/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules

import java.net.URI
import java.util.Locale

private const val MAX_VEHICLE_ACCESS_AUDIT_LOG_RETENTION_DAYS = 180

/** Splits the comma-separated DSA accepted languages into trimmed, non-blank language codes. */
fun AppConfig.Legal.acceptedLanguages(): List<String> =
    dsaAcceptedLanguages
        .split(',')
        .map { it.trim() }
        .filter { it.isNotBlank() }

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
