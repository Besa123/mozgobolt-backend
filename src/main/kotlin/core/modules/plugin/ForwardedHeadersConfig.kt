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
private const val IPV4_BYTE_COUNT = 4
private const val IPV6_BYTE_COUNT = 16
private const val IPV4_MAPPED_PREFIX_BITS = 96
private const val IPV4_MAPPED_PREFIX_BYTES = IPV4_MAPPED_PREFIX_BITS / BITS_PER_BYTE
private const val IPV4_MAPPED_FLAG_OFFSET = IPV4_MAPPED_PREFIX_BYTES - 2
private val DEFAULT_DEV_TRUSTED_PROXIES = setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "localhost")

/**
 * Returns the canonical text for an IP literal, normalizing IPv4-mapped IPv6
 * (`::ffff:a.b.c.d`, including expanded forms) to dotted IPv4. Returns null for hostnames.
 */
internal fun canonicalizeIpOrNull(raw: String): String? {
    val addressBytes = parseIpBytesOrNull(raw) ?: return null
    return InetAddress.getByAddress(addressBytes).hostAddress
}

private fun canonicalizeMappedIpv4OrOriginal(raw: String): String {
    val addressBytes = parseIpBytesOrNull(raw) ?: return raw
    val isMappedIpv4 = ':' in raw && addressBytes.size == IPV4_BYTE_COUNT
    return if (isMappedIpv4) addressBytes.toDottedDecimal() else raw
}

private fun parseIpBytesOrNull(raw: String): ByteArray? {
    val parsed = parseIpOrNull(raw) ?: return null
    if (parsed.size == IPV6_BYTE_COUNT && parsed.isIpv4Mapped()) {
        return parsed.copyOfRange(IPV4_MAPPED_PREFIX_BYTES, IPV6_BYTE_COUNT)
    }
    return parsed
}

private fun parseIpOrNull(raw: String): ByteArray? {
    val cleaned = raw.trim().removePrefix("[").removeSuffix("]")
    val hasNonHexLetter = cleaned.any { ch -> ch.isLetter() && ch.lowercaseChar() !in 'a'..'f' }
    if (cleaned.isEmpty() || hasNonHexLetter) return null
    return runCatching { InetAddress.getByName(cleaned).address }.getOrNull()
}

private fun ByteArray.isIpv4Mapped(): Boolean {
    if (size != IPV6_BYTE_COUNT) return false
    val hasZeroPrefix = (0 until IPV4_MAPPED_FLAG_OFFSET).all { index -> this[index].toInt() == 0 }
    val hasMappedFlag =
        this[IPV4_MAPPED_FLAG_OFFSET].toInt() and FULL_BYTE_MASK == FULL_BYTE_MASK &&
            this[IPV4_MAPPED_FLAG_OFFSET + 1].toInt() and FULL_BYTE_MASK == FULL_BYTE_MASK
    return hasZeroPrefix && hasMappedFlag
}

private fun ByteArray.toDottedDecimal(): String =
    joinToString(".") { byte -> (byte.toInt() and FULL_BYTE_MASK).toString() }

internal class TrustedProxyMatcher(
    entries: Set<String>,
) {
    private val hostnames = entries.filter { !it.contains('/') && parseIpBytesOrNull(it) == null }.toSet()
    private val cidrs =
        entries
            .mapNotNull { entry -> parseCidrOrExactIp(entry) }

    fun isEmpty(): Boolean = hostnames.isEmpty() && cidrs.isEmpty()

    fun matches(rawHostOrIp: String): Boolean {
        val candidate = rawHostOrIp.trim()
        if (candidate.isEmpty()) return false
        if (candidate in hostnames) return true
        val addressBytes = parseIpBytesOrNull(candidate)
        return addressBytes != null && cidrs.any { cidr -> cidr.matches(addressBytes) }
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
                val mask = FULL_BYTE_MASK shl BITS_PER_BYTE - remainingBits
                if (candidateBytes[fullBytes].toInt() and mask != networkBytes[fullBytes].toInt() and mask) {
                    return false
                }
            }
            return true
        }
    }

    private companion object {
        private fun parseCidrOrExactIp(raw: String): CidrBlock? {
            val trimmed = raw.trim()
            val parts = trimmed.split("/", limit = 2)
            val ipBytes = parseIpBytesOrNull(parts[0]) ?: return null
            val isMappedIpv6 = ':' in parts[0] && ipBytes.size == IPV4_BYTE_COUNT
            val maxPrefix = if (isMappedIpv6) IPV6_BYTE_COUNT * BITS_PER_BYTE else ipBytes.size * BITS_PER_BYTE
            val rawPrefix = if (parts.size == 2) parts[1] else null
            val prefix =
                normalizeMappedPrefix(rawPrefix = rawPrefix, maxPrefix = maxPrefix, isMappedIpv6 = isMappedIpv6)
                    ?: return null
            return CidrBlock(ipBytes, prefix)
        }

        private fun normalizeMappedPrefix(
            rawPrefix: String?,
            maxPrefix: Int,
            isMappedIpv6: Boolean,
        ): Int? {
            val requested = if (rawPrefix == null) maxPrefix else rawPrefix.toIntOrNull() ?: return null
            if (requested !in 0..maxPrefix) return null
            return if (isMappedIpv6) {
                requested.takeIf { it >= IPV4_MAPPED_PREFIX_BITS }?.minus(IPV4_MAPPED_PREFIX_BITS)
            } else {
                requested
            }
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
            return canonicalizeMappedIpv4OrOriginal(candidate)
        }
    }
    return canonicalizeMappedIpv4OrOriginal(chain.first())
}
