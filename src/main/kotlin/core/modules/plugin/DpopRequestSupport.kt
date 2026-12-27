/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.data.security.canonicalizeDpopHtu
import com.mozgobolt.core.domain.security.AuthConstants
import com.mozgobolt.core.domain.security.DpopProofContext
import com.mozgobolt.core.domain.security.DpopValidationResult
import com.mozgobolt.core.domain.security.DpopVerifier
import com.mozgobolt.core.routing.dto.response.respondProblem
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.util.AttributeKey

private const val DEFAULT_HTTP_PORT = 80
private const val DEFAULT_HTTPS_PORT = 443
private const val MAX_VALID_PORT = 65_535
private const val DPOP_REPLAY_STORE_RETRY_AFTER_SECONDS = "5"
private const val DPOP_CHALLENGE_HEADER =
    """DPoP realm="MozgoBolt", error="invalid_dpop_proof", algs="ES256 EdDSA""""

/** Parsed single `Authorization: <scheme> <rawToken>` header value. */
data class AuthorizationHeader(
    val scheme: String,
    val rawToken: String,
) {
    init {
        require(scheme.isNotBlank()) { "Authorization scheme must not be blank" }
        require(rawToken.isNotBlank()) { "Authorization token must not be blank" }
    }

    override fun toString(): String = "AuthorizationHeader(scheme=$scheme, rawToken=<redacted>)"
}

private data class HostAndPort(
    val host: String,
    val port: Int,
)

/** Result of extracting the `DPoP` request header, strictly rejecting duplicate headers. */
sealed interface DpopHeaderExtraction {
    /** No `DPoP` header was present on the request. */
    data object Absent : DpopHeaderExtraction

    /** Exactly one `DPoP` header was present with raw header value [raw]. */
    data class Present(
        val raw: String,
    ) : DpopHeaderExtraction {
        override fun toString(): String = "Present(raw=<redacted>)"
    }

    /** Multiple `DPoP` headers were sent on the request. */
    data object MultipleHeaders : DpopHeaderExtraction
}

/** DPoP-specific authentication failure recorded during credential validation for the challenge phase. */
internal sealed interface DpopChallengeOutcome {
    /** DPoP proof was missing, malformed, duplicated, bound to another key/token, or sent with wrong scheme. */
    data object InvalidProof : DpopChallengeOutcome

    /** DPoP replay store could not confirm proof freshness; callers must fail closed with `503`. */
    data object ReplayStoreUnavailable : DpopChallengeOutcome

    /** Server policy requires DPoP-bound tokens and rejected an unbound Bearer token. */
    data object DpopRequired : DpopChallengeOutcome
}

internal val DPOP_AUTH_CHALLENGE_ATTRIBUTE = AttributeKey<DpopChallengeOutcome>("dpop-auth-challenge")

/**
 * Extracts a single `DPoP` header from the request, returning [DpopHeaderExtraction.MultipleHeaders]
 * if more than one `DPoP` header is present.
 */
fun ApplicationCall.extractSingleDpopHeaderOrError(): DpopHeaderExtraction {
    val headers = request.headers.getAll(AuthConstants.HEADER_DPOP)
    return when {
        headers.isNullOrEmpty() -> DpopHeaderExtraction.Absent
        headers.size > 1 -> DpopHeaderExtraction.MultipleHeaders
        else -> DpopHeaderExtraction.Present(headers.single())
    }
}

/**
 * Computes the canonical RFC 9449 `htu` URI for this request from the resolved scheme,
 * host, port (preferring an explicit port on `Host` and otherwise defaulting by scheme),
 * and path (without query string or fragment).
 */
fun ApplicationCall.canonicalDpopHtu(): String {
    val scheme = resolvedRequestScheme()
    val hostAndPort = resolveHostAndPortForDpop(scheme)
    return canonicalizeDpopHtu(
        scheme = scheme,
        host = hostAndPort.host,
        port = hostAndPort.port,
        rawPath = request.path(),
    )
}

private fun ApplicationCall.resolveHostAndPortForDpop(scheme: String): HostAndPort {
    val defaultPort = if (scheme.equals("https", ignoreCase = true)) DEFAULT_HTTPS_PORT else DEFAULT_HTTP_PORT
    val rawHostHeader = request.header(HttpHeaders.Host)?.trim().orEmpty()
    if (rawHostHeader.isEmpty()) {
        return HostAndPort(host = request.origin.serverHost, port = request.origin.serverPort)
    }
    return parseHostHeaderPort(rawHostHeader, defaultPort)
        ?: HostAndPort(host = request.origin.serverHost, port = defaultPort)
}

private fun parseHostHeaderPort(
    rawHostHeader: String,
    defaultPort: Int,
): HostAndPort? =
    if (rawHostHeader.startsWith('[')) {
        parseIpv6HostHeaderPort(rawHostHeader, defaultPort)
    } else {
        parseHostnameHeaderPort(rawHostHeader, defaultPort)
    }

private fun parseIpv6HostHeaderPort(
    rawHostHeader: String,
    defaultPort: Int,
): HostAndPort? {
    val closingBracket = rawHostHeader.indexOf(']')
    if (closingBracket <= 1) return null
    val host = rawHostHeader.substring(0, closingBracket + 1)
    val remainder = rawHostHeader.substring(closingBracket + 1)
    if (remainder.isEmpty()) return HostAndPort(host = host, port = defaultPort)
    val port = remainder.removePrefix(":").toIntOrNull()?.takeIf { it in 1..MAX_VALID_PORT }
    return port?.let { HostAndPort(host = host, port = it) }
}

private fun parseHostnameHeaderPort(
    rawHostHeader: String,
    defaultPort: Int,
): HostAndPort? {
    val colonIndex = rawHostHeader.lastIndexOf(':')
    if (colonIndex <= 0) return HostAndPort(host = rawHostHeader, port = defaultPort)
    val host = rawHostHeader.substring(0, colonIndex)
    val port = rawHostHeader.substring(colonIndex + 1).toIntOrNull()?.takeIf { it in 1..MAX_VALID_PORT }
    return port?.let { HostAndPort(host = host, port = it) }
}

/** Outcome of optional DPoP proof verification on token-issuing endpoints (`/login`, `/refresh`). */
sealed interface OptionalDpopProofResult {
    /** No `DPoP` header was supplied and server policy allows unbound sessions. */
    data object Unbound : OptionalDpopProofResult

    /** A valid `DPoP` proof was verified and bound to [jkt]. */
    data class Bound(
        val jkt: String,
    ) : OptionalDpopProofResult

    /** `DPoP` header was missing (when required), duplicated, or failed RFC 9449 validation. */
    data object InvalidProof : OptionalDpopProofResult

    /** The DPoP replay cache could not confirm freshness; callers must fail closed with `503`. */
    data object ReplayStoreUnavailable : OptionalDpopProofResult
}

/** Verifies an optional (or required when [isDpopRequired]) `DPoP` proof header for `/login` or `/refresh`. */
@Suppress("SuspendFunWithCoroutineScopeReceiver")
suspend fun ApplicationCall.verifyOptionalDpopProof(
    dpopVerifier: DpopVerifier?,
    isDpopRequired: Boolean,
): OptionalDpopProofResult =
    when (val extraction = extractSingleDpopHeaderOrError()) {
        DpopHeaderExtraction.Absent -> {
            if (isDpopRequired) OptionalDpopProofResult.InvalidProof else OptionalDpopProofResult.Unbound
        }

        DpopHeaderExtraction.MultipleHeaders -> {
            OptionalDpopProofResult.InvalidProof
        }

        is DpopHeaderExtraction.Present -> {
            verifyPresentOptionalDpopProof(
                rawProof = extraction.raw,
                dpopVerifier = dpopVerifier,
            )
        }
    }

@Suppress("SuspendFunWithCoroutineScopeReceiver")
private suspend fun ApplicationCall.verifyPresentOptionalDpopProof(
    rawProof: String,
    dpopVerifier: DpopVerifier?,
): OptionalDpopProofResult {
    val verifier = dpopVerifier ?: return OptionalDpopProofResult.InvalidProof
    val context =
        DpopProofContext(
            httpMethod = request.httpMethod.value,
            canonicalHttpUri = canonicalDpopHtu(),
            accessToken = null,
            expectedJkt = null,
        )
    return when (val result = verifier.verify(rawProof, context)) {
        is DpopValidationResult.Valid -> OptionalDpopProofResult.Bound(result.jkt)
        is DpopValidationResult.Invalid -> OptionalDpopProofResult.InvalidProof
        DpopValidationResult.ReplayStoreUnavailable -> OptionalDpopProofResult.ReplayStoreUnavailable
    }
}

/** Responds with RFC 9449 `401 INVALID_DPOP_PROOF` + `WWW-Authenticate: DPoP` header. */
@Suppress("SuspendFunWithCoroutineScopeReceiver")
suspend fun ApplicationCall.respondInvalidDpopProof() {
    response.headers.append(HttpHeaders.WWWAuthenticate, DPOP_CHALLENGE_HEADER)
    respondProblem(
        status = HttpStatusCode.Unauthorized,
        code = "INVALID_DPOP_PROOF",
        detail = "DPoP proof is missing, invalid, or does not match the bound session key",
    )
}

/** Responds with `503 DPOP_REPLAY_STORE_UNAVAILABLE` + `Retry-After: 5`. */
@Suppress("SuspendFunWithCoroutineScopeReceiver")
suspend fun ApplicationCall.respondDpopReplayStoreUnavailable() {
    response.header(HttpHeaders.RetryAfter, DPOP_REPLAY_STORE_RETRY_AFTER_SECONDS)
    respondProblem(
        status = HttpStatusCode.ServiceUnavailable,
        code = "DPOP_REPLAY_STORE_UNAVAILABLE",
        detail = "DPoP replay protection store is temporarily unavailable",
    )
}

/**
 * Extracts `(scheme, token)` from a single `Authorization: <scheme> <token>` header,
 * returning `null` if missing, duplicated, or malformed.
 */
fun ApplicationCall.extractAuthorizationSchemeAndToken(): AuthorizationHeader? {
    val authHeaders = request.headers.getAll(HttpHeaders.Authorization)
    if (authHeaders == null || authHeaders.size != 1) return null
    val headerValue = authHeaders.single().trim()
    val separatorIndex = headerValue.indexOfFirst { ch -> ch == ' ' || ch == '\t' }
    if (separatorIndex <= 0) return null
    val scheme = headerValue.substring(0, separatorIndex)
    val token = headerValue.substring(separatorIndex + 1).trim()
    val isValidToken = token.isNotEmpty() && token.none(Char::isWhitespace) && token.none(Char::isISOControl)
    return if (isValidToken) AuthorizationHeader(scheme = scheme, rawToken = token) else null
}
