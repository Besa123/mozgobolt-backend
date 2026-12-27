/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.modules.appEnvironment
import com.mozgobolt.core.utility.functions.runSyncCatching
import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.plugins.origin
import io.ktor.util.AttributeKey
import java.net.InetAddress
import java.util.Locale

private const val BITS_PER_BYTE = 8
private const val FULL_BYTE_MASK = 0xFF
private const val IPV4_BYTE_COUNT = 4
private const val IPV6_BYTE_COUNT = 16
private const val IPV4_MAPPED_PREFIX_BITS = 96
private const val IPV4_MAPPED_PREFIX_BYTES = IPV4_MAPPED_PREFIX_BITS / BITS_PER_BYTE
private const val IPV4_MAPPED_FLAG_OFFSET = IPV4_MAPPED_PREFIX_BYTES - 2
private const val ASCII_SPACE_CODE = 0x20
private const val ASCII_DEL_CODE = 0x7F
private const val MAX_HTTP_BYTE_CODE = 0xFF
private const val MIN_TCP_PORT = 1
private const val MAX_TCP_PORT = 65_535
private const val HTTP_TCHAR_SYMBOLS = "!#$%&'*+-.^_`|~"
private val DEFAULT_DEV_TRUSTED_PROXIES = setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "localhost")
private val RESOLVED_REQUEST_SCHEME_ATTRIBUTE = AttributeKey<String>("resolved-request-scheme")
private val FORWARDED_HEADER_PARSER = ForwardedHeaderParser()

/**
 * Returns the canonical text for an IP literal, normalizing IPv4-mapped IPv6
 * (`::ffff:a.b.c.d`, including expanded forms) to dotted IPv4. Returns null for hostnames.
 */
internal fun canonicalizeIpOrNull(raw: String): String? {
    val addressBytes = parseIpBytesOrNull(raw) ?: return null
    return InetAddress.getByAddress(addressBytes).hostAddress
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
    if (cleaned.isEmpty()) return null
    val isValidLiteral =
        if (':' in cleaned) {
            cleaned.all { ch -> ch.isDigit() || ch.lowercaseChar() in 'a'..'f' || ch == ':' || ch == '.' }
        } else {
            '.' in cleaned && cleaned.all { ch -> ch.isDigit() || ch == '.' }
        }
    if (!isValidLiteral) return null
    return runSyncCatching { InetAddress.getByName(cleaned).address }.getOrNull()
}

private fun ByteArray.isIpv4Mapped(): Boolean {
    if (size != IPV6_BYTE_COUNT) return false
    val hasZeroPrefix = (0 until IPV4_MAPPED_FLAG_OFFSET).all { index -> this[index].toInt() == 0 }
    val hasMappedFlag =
        this[IPV4_MAPPED_FLAG_OFFSET].toInt() and FULL_BYTE_MASK == FULL_BYTE_MASK &&
            this[IPV4_MAPPED_FLAG_OFFSET + 1].toInt() and FULL_BYTE_MASK == FULL_BYTE_MASK
    return hasZeroPrefix && hasMappedFlag
}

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
                val shiftBits = BITS_PER_BYTE - remainingBits
                val mask = (FULL_BYTE_MASK shl shiftBits) and FULL_BYTE_MASK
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

internal data class ForwardedResolution(
    val clientIp: String?,
    val scheme: String?,
) {
    companion object {
        val INVALID = ForwardedResolution(clientIp = null, scheme = null)
    }
}

private data class ParsedForwardedElement(
    val forIp: String,
    val proto: String?,
    val hasProto: Boolean,
)

private class ForwardedHeaderParser {
    fun resolve(
        headerValues: List<String>,
        trustedProxies: TrustedProxyMatcher,
    ): ForwardedResolution {
        val elements = splitForwardedElements(headerValues) ?: return ForwardedResolution.INVALID
        var resolvedScheme: String? = null
        var isSchemeLocked = false
        var selectedIp: String? = null
        // Walk right-to-left: strip trusted proxy hops from the right and stop at the first untrusted client IP.
        for (rawElement in elements.asReversed()) {
            val parsed = parseElement(rawElement) ?: return ForwardedResolution.INVALID
            if (!isSchemeLocked && parsed.hasProto) {
                resolvedScheme = parsed.proto
                isSchemeLocked = true
            }
            selectedIp = parsed.forIp
            if (!trustedProxies.matches(parsed.forIp)) break
        }
        return ForwardedResolution(clientIp = selectedIp, scheme = resolvedScheme)
    }

    private fun splitForwardedElements(headerValues: List<String>): List<String>? {
        val splitHeaders = headerValues.map { splitUnquoted(it, ',') }
        if (splitHeaders.any { it == null }) return null
        return splitHeaders.filterNotNull().flatten().takeIf(List<String>::isNotEmpty)
    }

    private fun splitUnquoted(
        input: String,
        delimiter: Char,
    ): List<String>? {
        if (input.any(::isDisallowedHeaderChar)) return null
        val parts = mutableListOf<String>()
        var start = 0
        var isInQuotes = false
        var isEscaped = false
        for (index in input.indices) {
            val ch = input[index]
            when {
                isEscaped -> {
                    isEscaped = false
                }

                isInQuotes && ch == '\\' -> {
                    isEscaped = true
                }

                ch == '"' -> {
                    isInQuotes = !isInQuotes
                }

                !isInQuotes && ch == delimiter -> {
                    parts += input.substring(start, index)
                    start = index + 1
                }
            }
        }
        val hasUnclosedQuote = isInQuotes || isEscaped
        if (hasUnclosedQuote) return null
        parts += input.substring(start)
        return parts
    }

    private fun parseElement(rawElement: String): ParsedForwardedElement? {
        val trimmed = rawElement.trim()
        val rawPairs = if (trimmed.isEmpty()) null else splitUnquoted(trimmed, ';')
        val pairs = rawPairs?.run { map(String::trim).filter(String::isNotEmpty) }.orEmpty()
        val parsedParams = pairs.mapNotNull(::parseParameter)
        if (pairs.isEmpty() || parsedParams.size != pairs.size) return null
        return buildElement(parsedParams)
    }

    private fun buildElement(params: List<Pair<String, String>>): ParsedForwardedElement? {
        val forValues = params.mapNotNull { (name, value) -> value.takeIf { name == "for" } }
        val protoValues = params.mapNotNull { (name, value) -> value.takeIf { name == "proto" } }
        val forIp = forValues.singleOrNull()?.let(::parseForwardedForIpOrNull)
        val hasValidProtoCount = protoValues.size <= 1
        if (forIp == null || !hasValidProtoCount) return null
        val protoRaw = protoValues.singleOrNull()
        return ParsedForwardedElement(
            forIp = forIp,
            proto = protoRaw?.let(::normalizeHttpSchemeOrNull),
            hasProto = protoRaw != null,
        )
    }

    private fun parseParameter(rawPair: String): Pair<String, String>? {
        val equalsIndex = rawPair.indexOf('=')
        if (equalsIndex <= 0) return null
        val name = rawPair.substring(0, equalsIndex).lowercase(Locale.ROOT)
        val rawValue = rawPair.substring(equalsIndex + 1)
        val parsedValue =
            when {
                !isHttpToken(name) -> null
                rawValue.startsWith('"') -> parseQuotedString(rawValue)
                else -> rawValue.takeIf(::isHttpToken)
            }
        return parsedValue?.let { name to it }
    }

    private fun parseQuotedString(raw: String): String? {
        if (raw.length < 2 || !raw.endsWith('"')) return null
        val unescaped = StringBuilder(raw.length)
        var isEscaped = false
        for (index in 1 until raw.lastIndex) {
            val ch = raw[index]
            when {
                isDisallowedHeaderChar(ch) || (!isEscaped && ch == '"') -> {
                    return null
                }

                isEscaped -> {
                    unescaped.append(ch)
                    isEscaped = false
                }

                ch == '\\' -> {
                    isEscaped = true
                }

                else -> {
                    unescaped.append(ch)
                }
            }
        }
        return if (isEscaped) null else unescaped.toString()
    }

    private fun parseForwardedForIpOrNull(value: String): String? {
        val isObfuscatedOrUnknown = value.equals("unknown", ignoreCase = true) || value.startsWith('_')
        if (value.isEmpty() || isObfuscatedOrUnknown) {
            return null
        }
        return when {
            value.startsWith('[') -> parseBracketedIpv6ForOrNull(value)
            ':' in value -> parseIpv4WithPortOrNull(value)
            '.' in value -> canonicalizeIpOrNull(value)
            else -> null
        }
    }

    private fun parseBracketedIpv6ForOrNull(value: String): String? {
        val closeBracket = value.indexOf(']')
        if (closeBracket <= 1) return null
        val ipPart = value.substring(1, closeBracket)
        val remainder = value.substring(closeBracket + 1)
        val hasPortSuffix = remainder.startsWith(':') && isValidPort(remainder.substring(1))
        val hasValidPort = remainder.isEmpty() || hasPortSuffix
        return if (':' in ipPart && hasValidPort) canonicalizeIpOrNull(ipPart) else null
    }

    private fun parseIpv4WithPortOrNull(value: String): String? {
        val firstColon = value.indexOf(':')
        val hasSingleColon = firstColon == value.lastIndexOf(':')
        val ipPart = value.substring(0, firstColon)
        val portPart = value.substring(firstColon + 1)
        val isValidIpv4WithPort = hasSingleColon && '.' in ipPart && isValidPort(portPart)
        return if (isValidIpv4WithPort) canonicalizeIpOrNull(ipPart) else null
    }

    private fun isValidPort(raw: String): Boolean {
        if (raw.isEmpty() || !raw.all { ch -> ch in '0'..'9' }) return false
        val port = raw.toIntOrNull() ?: return false
        return port in MIN_TCP_PORT..MAX_TCP_PORT
    }

    private fun isHttpToken(raw: String): Boolean =
        raw.isNotEmpty() &&
            raw.all { ch ->
                when (ch) {
                    in 'a'..'z', in 'A'..'Z', in '0'..'9' -> true
                    else -> ch in HTTP_TCHAR_SYMBOLS
                }
            }

    private fun isDisallowedHeaderChar(ch: Char): Boolean {
        if (ch == '\t') return false
        return ch.code < ASCII_SPACE_CODE || ch.code == ASCII_DEL_CODE || ch.code > MAX_HTTP_BYTE_CODE
    }
}

fun Application.configureForwardedHeaders() {
    val appEnv = appEnvironment()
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
            appEnv.isLocalOrTest -> DEFAULT_DEV_TRUSTED_PROXIES
            else -> emptySet()
        }
    val matcher = TrustedProxyMatcher(trustedEntries)
    if (matcher.isEmpty()) return

    intercept(ApplicationCallPipeline.Setup) {
        val peerAddress = call.request.local.remoteAddress
        val peerHost = call.request.local.remoteHost
        val isTrustedPeer = matcher.matches(peerAddress) || matcher.matches(peerHost)
        if (isTrustedPeer) {
            val forwardedHeaders = call.request.headers.getAll(HttpHeaders.Forwarded)
            val resolution =
                if (forwardedHeaders != null) {
                    // Fail-closed precedence: never fall back to X-Forwarded-* once a Forwarded header is present.
                    resolveForwardedHeaders(forwardedHeaders, matcher)
                } else {
                    ForwardedResolution(
                        clientIp =
                            call.request.headers
                                .getAll(HttpHeaders.XForwardedFor)
                                ?.let { extractClientIpFromXForwardedFor(it, matcher) },
                        scheme =
                            call.request.headers
                                .getAll(HttpHeaders.XForwardedProto)
                                ?.let(::extractSchemeFromXForwardedProto),
                    )
                }
            applyForwardedResolution(call, resolution)
        }
    }
}

/**
 * Returns the resolved request scheme (`"http"` or `"https"`), preferring a validated `proto` /
 * `X-Forwarded-Proto` from a trusted proxy when present and otherwise falling back to the direct
 * origin scheme.
 */
fun ApplicationCall.resolvedRequestScheme(): String =
    attributes.getOrNull(RESOLVED_REQUEST_SCHEME_ATTRIBUTE)
        ?: request.origin.scheme.lowercase(Locale.ROOT)

private fun applyForwardedResolution(
    call: ApplicationCall,
    resolution: ForwardedResolution,
) {
    if (resolution.clientIp != null) {
        call.mutableOriginConnectionPoint.remoteHost = resolution.clientIp
        call.mutableOriginConnectionPoint.remoteAddress = resolution.clientIp
    }
    if (resolution.scheme != null) {
        call.attributes.put(RESOLVED_REQUEST_SCHEME_ATTRIBUTE, resolution.scheme)
    }
}

internal fun resolveForwardedHeaders(
    headerValues: List<String>,
    trustedProxies: TrustedProxyMatcher,
): ForwardedResolution = FORWARDED_HEADER_PARSER.resolve(headerValues, trustedProxies)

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
    // untrusted client IP literal so a client cannot spoof entries or arbitrary rate-limit keys.
    for (index in chain.indices.reversed()) {
        val candidate = chain[index]
        if (!trustedProxies.matches(candidate)) {
            return canonicalizeIpOrNull(candidate)
        }
    }
    return canonicalizeIpOrNull(chain.first())
}

internal fun extractSchemeFromXForwardedProto(headerValues: List<String>): String? {
    val candidate =
        headerValues
            .flatMap { it.split(",") }
            .map(String::trim)
            .filter(String::isNotEmpty)
            .lastOrNull()
    return candidate?.let(::normalizeHttpSchemeOrNull)
}

private fun normalizeHttpSchemeOrNull(raw: String): String? =
    when {
        raw.equals("http", ignoreCase = true) -> "http"
        raw.equals("https", ignoreCase = true) -> "https"
        else -> null
    }
