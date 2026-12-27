/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.security

import kotlin.time.Duration

/** Request and token-binding context against which an RFC 9449 DPoP proof is verified. */
data class DpopProofContext(
    /** Expected HTTP method of the request (for example, `POST` or `GET`). */
    val httpMethod: String,
    /** Canonicalized HTTP target URI without query string or fragment (`htu`). */
    val canonicalHttpUri: String,
    /** Presented access token bound via `ath`, or `null` on token issuance/refresh endpoints. */
    val accessToken: String? = null,
    /** Expected RFC 7638 JWK SHA-256 thumbprint (`cnf.jkt`) when validating a bound token. */
    val expectedJkt: String? = null,
) {
    init {
        require(httpMethod.isNotBlank()) { "DPoP HTTP method must not be blank" }
        require(canonicalHttpUri.isNotBlank()) { "DPoP canonicalHttpUri must not be blank" }
        require(expectedJkt == null || expectedJkt.isNotBlank()) { "DPoP expectedJkt must not be blank when set" }
    }

    override fun toString(): String =
        "DpopProofContext(httpMethod=$httpMethod, canonicalHttpUri=$canonicalHttpUri, " +
            "accessToken=<redacted>, expectedJkt=${expectedJkt ?: "<none>"})"
}

/** Outcome of validating a client-supplied RFC 9449 DPoP proof JWT. */
sealed interface DpopValidationResult {
    /** The proof is cryptographically valid, bound to the request context, and fresh. */
    data class Valid(
        /** Base64url-encoded SHA-256 RFC 7638 JWK thumbprint of the proof's public key. */
        val jkt: String,
    ) : DpopValidationResult

    /** The proof failed syntactic, cryptographic, claim-binding, or replay checks. */
    data class Invalid(
        /** Safe, non-secret diagnostic reason describing why the proof was rejected. */
        val reason: String,
    ) : DpopValidationResult

    /** The replay store could not confirm proof freshness; callers must fail closed. */
    data object ReplayStoreUnavailable : DpopValidationResult
}

/** Verifies RFC 9449 DPoP proof headers against an HTTP request context. */
interface DpopVerifier {
    /** Validates [rawProofHeader] against [context], returning the derived JWK thumbprint or failure state. */
    suspend fun verify(
        rawProofHeader: String?,
        context: DpopProofContext,
    ): DpopValidationResult
}

/** Outcome of atomically checking and recording a `(jkt, jti)` pair in a replay cache. */
sealed interface DpopReplayResult {
    /** The `(jkt, jti)` pair had not been seen and is now recorded for the replay window. */
    data object Accepted : DpopReplayResult

    /** The `(jkt, jti)` pair was already recorded within the active replay window. */
    data object Replayed : DpopReplayResult

    /** The backing replay store failed, timed out, or could not safely admit the entry. */
    data object StoreUnavailable : DpopReplayResult
}

/**
 * Bounded-TTL replay cache tracking `(jkt, jti)` identifiers for verified DPoP proofs.
 *
 * Contract:
 * - Preconditions (`Q`): `jkt.isNotBlank()`, `jti.isNotBlank()`, `ttl.inWholeMilliseconds > 0L`
 *   (all implementations throw `IllegalArgumentException` on violation).
 * - Postconditions (`R`): first unseen `(jkt, jti)` returns [DpopReplayResult.Accepted] and records it
 *   for at least `ttl.inWholeMilliseconds` ms; any duplicate within the active window returns
 *   [DpopReplayResult.Replayed]; saturation or store failure fails closed with
 *   [DpopReplayResult.StoreUnavailable].
 */
fun interface DpopReplayCache {
    /** Atomically records [jti] under [jkt] for [ttl] if not already present. */
    suspend fun markIfFresh(
        jkt: String,
        jti: String,
        ttl: Duration,
    ): DpopReplayResult
}
