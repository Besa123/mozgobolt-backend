/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules

import java.net.URI
import java.util.Locale

/** Returns [AppConfig.Database.directUrl] when configured, otherwise the pooled [AppConfig.Database.url]. */
fun AppConfig.Database.effectiveDirectUrl(): String = directUrl.ifBlank { url }

/** Returns [AppConfig.Database.migrationUser] when configured, otherwise the runtime [AppConfig.Database.user]. */
fun AppConfig.Database.effectiveMigrationUser(): String = migrationUser.ifBlank { user }

/** Returns [AppConfig.Database.migrationPassword] when configured, otherwise [AppConfig.Database.password]. */
fun AppConfig.Database.effectiveMigrationPassword(): String = migrationPassword.ifBlank { password }

/** Splits the comma-separated allowed CORS hosts into trimmed, non-blank hostnames. */
fun AppConfig.Cors.hosts(): List<String> =
    allowedHosts
        .split(",")
        .map { it.trim() }
        .filter { it.isNotBlank() }

/** Parses the comma-separated `kid=secret` entries of [AppConfig.Security.emailOutboxPreviousKeys]. */
fun AppConfig.Security.parsedEmailOutboxPreviousKeys(): Map<String, String> =
    parseKidSecretMap(raw = emailOutboxPreviousKeys, envName = "EMAIL_OUTBOX_PREVIOUS_KEYS")

/** Parses the comma-separated `kid=secret` entries of [AppConfig.Security.totpEncryptionPreviousKeys]. */
fun AppConfig.Security.parsedTotpPreviousKeys(): Map<String, String> =
    parseKidSecretMap(raw = totpEncryptionPreviousKeys, envName = "TOTP_ENCRYPTION_PREVIOUS_KEYS")

private fun parseKidSecretMap(
    raw: String,
    envName: String,
): Map<String, String> {
    if (raw.isBlank()) return emptyMap()
    val keys = linkedMapOf<String, String>()
    for (rawEntry in raw.split(',')) {
        val entry = rawEntry.trim()
        require(entry.isNotBlank()) { "$envName entry must not be blank" }
        val separatorIndex = entry.indexOf('=')
        require(separatorIndex > 0) { "Invalid $envName entry; expected kid=secret" }
        val kid = entry.substring(0, separatorIndex).trim()
        val secret = entry.substring(separatorIndex + 1).trim()
        require(kid.isNotBlank() && ':' !in kid) { "Invalid $envName key ID '$kid'" }
        require(secret.isNotBlank()) { "$envName secret for '$kid' must not be blank" }
        require(kid !in keys) { "Duplicate $envName key ID '$kid'" }
        keys[kid] = secret
    }
    return keys.toMap()
}

/** Parses the comma-separated rotation keys of [AppConfig.Security.tokenHmacPreviousKeys]. */
fun AppConfig.Security.parsedTokenHmacPreviousKeys(): List<String> {
    if (tokenHmacPreviousKeys.isBlank()) return emptyList()
    val parsedKeys =
        tokenHmacPreviousKeys
            .split(',')
            .map { rawEntry ->
                val trimmed = rawEntry.trim()
                require(trimmed.isNotBlank()) { "TOKEN_HMAC_PREVIOUS_KEYS entry must not be blank" }
                trimmed
            }
    return parsedKeys.distinct()
}

/**
 * Returns the lowercase set of first-party hosts allowed in vehicle `pictureUrl` fields,
 * combining [AppConfig.Media.allowedPictureHosts] with the HTTPS host of [AppConfig.baseUrl]
 * when configured.
 */
fun AppConfig.allowedPictureHosts(): Set<String> =
    buildSet {
        media.allowedPictureHosts
            .split(',')
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter(String::isNotBlank)
            .forEach(::add)
        parseHttpsHostOrNull(baseUrl)?.let(::add)
    }

private fun parseHttpsHostOrNull(rawUrl: String): String? {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return null
    val uri =
        try {
            URI.create(trimmed)
        } catch (_: IllegalArgumentException) {
            return null
        }
    val host = if (uri.scheme.equals("https", ignoreCase = true)) uri.host?.trim() else null
    return if (host.isNullOrEmpty()) null else host.lowercase(Locale.ROOT)
}

internal fun AppConfig.ObjectStorage.validateTimeouts() {
    require(apiCallTimeoutMs > 0L) {
        "OBJECT_STORAGE_API_CALL_TIMEOUT_MS must be greater than zero"
    }
    require(apiCallAttemptTimeoutMs > 0L) {
        "OBJECT_STORAGE_API_CALL_ATTEMPT_TIMEOUT_MS must be greater than zero"
    }
    require(apiCallTimeoutMs >= apiCallAttemptTimeoutMs) {
        "OBJECT_STORAGE_API_CALL_TIMEOUT_MS must be greater than or equal to " +
            "OBJECT_STORAGE_API_CALL_ATTEMPT_TIMEOUT_MS"
    }
}
