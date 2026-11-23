/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.plugins.mutableOriginConnectionPoint
import java.net.InetAddress

private const val PRODUCTION_ENVIRONMENT = "production"
private const val BITS_PER_BYTE = 8
private const val FULL_BYTE_MASK = 0xFF
private val DEFAULT_DEV_TRUSTED_PROXIES = setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "localhost")

internal class TrustedProxyMatcher(
    entries: Set<String>,
) {
    private val hostnames = entries.filter { !it.contains('/') && parseIpOrNull(it) == null }.toSet()
    private val cidrs =
        entries
            .mapNotNull { entry -> parseCidrOrExactIp(entry) }

    fun isEmpty(): Boolean = hostnames.isEmpty() && cidrs.isEmpty()

    fun matches(rawHostOrIp: String): Boolean {
        val candidate = rawHostOrIp.trim()
        if (candidate.isEmpty()) return false
        if (candidate in hostnames) return true
        val addressBytes = parseIpOrNull(candidate) ?: return false
        return cidrs.any { cidr -> cidr.matches(addressBytes) }
    }

    private class CidrBlock(
        private val networkBytes: ByteArray,
        private val prefixLength: Int,
    ) {
        fun matches(candidateBytes: ByteArray): Boolean {
            if (candidateBytes.size != networkBytes.size) return false
            val fullBytes = prefixLength / BITS_PER_BYTE
            val remainingBits = prefixLength % BITS_PER_BYTE
            for (index in 0 until fullBytes) {
                if (candidateBytes[index] != networkBytes[index]) return false
            }
            if (remainingBits > 0) {
                val mask = FULL_BYTE_MASK shl (BITS_PER_BYTE - remainingBits)
                if ((candidateBytes[fullBytes].toInt() and mask) != (networkBytes[fullBytes].toInt() and mask)) {
                    return false
                }
            }
            return true
        }
    }

    private companion object {
        private fun parseIpOrNull(raw: String): ByteArray? {
            val cleaned = raw.trim().removePrefix("[").removeSuffix("]")
            val hasNonHexLetter = cleaned.any { ch -> ch.isLetter() && ch.lowercaseChar() !in 'a'..'f' }
            if (cleaned.isEmpty() || hasNonHexLetter) return null
            return runCatching { InetAddress.getByName(cleaned).address }.getOrNull()
        }

        private fun parseCidrOrExactIp(raw: String): CidrBlock? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val parts = trimmed.split("/", limit = 2)
            val ipBytes = parseIpOrNull(parts[0]) ?: return null
            val maxPrefix = ipBytes.size * BITS_PER_BYTE
            val prefix =
                if (parts.size == 2) {
                    parts[1].toIntOrNull()?.takeIf { it in 0..maxPrefix } ?: return null
                } else {
                    maxPrefix
                }
            return CidrBlock(ipBytes, prefix)
        }
    }
}

fun Application.configureForwardedHeaders() {
    val env = environment.config.propertyOrNull("ktor.environment")?.getString() ?: "local"
    val configuredProxies =
        environment.config
            .propertyOrNull("app.security.trustedProxies")
            ?.getString()
            .orEmpty()
            .split(",")
            .map(String::trim)
            .filter(String::isNotBlank)
            .toSet()

    val trustedEntries =
        when {
            configuredProxies.isNotEmpty() -> configuredProxies
            env != PRODUCTION_ENVIRONMENT -> DEFAULT_DEV_TRUSTED_PROXIES
            else -> emptySet()
        }
    val matcher = TrustedProxyMatcher(trustedEntries)
    if (matcher.isEmpty()) return

    intercept(ApplicationCallPipeline.Setup) {
        val peerAddress = call.request.local.remoteAddress
        val peerHost = call.request.local.remoteHost
        val isTrustedPeer = matcher.matches(peerAddress) || matcher.matches(peerHost)
        val forwardedFor =
            if (isTrustedPeer) call.request.headers.getAll(HttpHeaders.XForwardedFor) else null
        val clientIp = forwardedFor?.let { extractClientIpFromXForwardedFor(it, matcher) }
        if (clientIp != null) {
            call.mutableOriginConnectionPoint.remoteHost = clientIp
            call.mutableOriginConnectionPoint.remoteAddress = clientIp
        }
    }
}

internal fun extractClientIpFromXForwardedFor(
    headerValues: List<String>,
    trustedProxies: TrustedProxyMatcher,
): String? {
    val chain =
        headerValues
            .flatMap { it.split(",") }
            .map(String::trim)
            .filter(String::isNotEmpty)
    if (chain.isEmpty()) return null

    // Walk right-to-left: skip trusted proxies appending to the right, and return the first
    // untrusted client IP so a client cannot spoof entries on the left.
    for (index in chain.indices.reversed()) {
        val candidate = chain[index]
        if (!trustedProxies.matches(candidate)) {
            return candidate
        }
    }
    return chain.first()
}
