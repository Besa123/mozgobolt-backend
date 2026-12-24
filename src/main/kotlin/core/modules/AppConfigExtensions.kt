/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules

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
fun AppConfig.Security.parsedEmailOutboxPreviousKeys(): Map<String, String> {
    if (emailOutboxPreviousKeys.isBlank()) return emptyMap()
    val keys = linkedMapOf<String, String>()
    for (rawEntry in emailOutboxPreviousKeys.split(',')) {
        val entry = rawEntry.trim()
        require(entry.isNotBlank()) { "EMAIL_OUTBOX_PREVIOUS_KEYS entry must not be blank" }
        val separatorIndex = entry.indexOf('=')
        require(separatorIndex > 0) { "Invalid EMAIL_OUTBOX_PREVIOUS_KEYS entry; expected kid=secret" }
        val kid = entry.substring(0, separatorIndex).trim()
        val secret = entry.substring(separatorIndex + 1).trim()
        require(kid.isNotBlank() && ':' !in kid) { "Invalid EMAIL_OUTBOX_PREVIOUS_KEYS key ID '$kid'" }
        require(secret.isNotBlank()) { "EMAIL_OUTBOX_PREVIOUS_KEYS secret for '$kid' must not be blank" }
        require(kid !in keys) { "Duplicate EMAIL_OUTBOX_PREVIOUS_KEYS key ID '$kid'" }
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
