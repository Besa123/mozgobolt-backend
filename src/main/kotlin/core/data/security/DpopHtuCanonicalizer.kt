/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

private const val SCHEME_HTTP = "http"
private const val SCHEME_HTTPS = "https"
private const val PORT_HTTP = 80
private const val PORT_HTTPS = 443

internal fun JsonObject.stringFieldOrNull(name: String): String? =
    (this[name] as? JsonPrimitive)?.run { takeIf { isString }?.content }

internal fun decodeStrictDpopJsonObject(bytes: ByteArray): JsonObject? {
    val jsonText =
        try {
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        } ?: return null

    return try {
        Json.parseToJsonElement(jsonText) as? JsonObject
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

/**
 * Canonicalizes an HTTP target URI (`htu`) per RFC 9449 §4.2: lowercases scheme and host,
 * omits default `:80`/`:443` ports, and strips any query string or fragment.
 */
fun canonicalizeDpopHtu(
    scheme: String,
    host: String,
    port: Int,
    rawPath: String,
): String {
    val normalizedScheme = scheme.trim().lowercase(Locale.ROOT)
    require(normalizedScheme == SCHEME_HTTP || normalizedScheme == SCHEME_HTTPS) {
        "Unsupported DPoP HTTP scheme"
    }
    val trimmedHost = host.trim().lowercase(Locale.ROOT)
    require(trimmedHost.isNotBlank()) { "DPoP host must not be blank" }
    val formattedHost = if (':' in trimmedHost && !trimmedHost.startsWith('[')) "[$trimmedHost]" else trimmedHost
    val defaultPort = if (normalizedScheme == SCHEME_HTTP) PORT_HTTP else PORT_HTTPS
    val authority = if (port <= 0 || port == defaultPort) formattedHost else "$formattedHost:$port"
    val pathOnly = rawPath.substringBefore('#').substringBefore('?')
    val normalizedPath =
        when {
            pathOnly.isEmpty() -> "/"
            pathOnly.startsWith('/') -> pathOnly
            else -> "/$pathOnly"
        }
    return "$normalizedScheme://$authority$normalizedPath"
}
