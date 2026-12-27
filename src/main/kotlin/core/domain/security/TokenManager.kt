/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.security

import java.time.Instant

/** Generates, verifies, and hashes authentication tokens. */
interface TokenManager {
    /** Creates an access token for a user, role, and refresh-token family at [issuedAt]. */
    fun generateAccessToken(
        userId: Long,
        role: String,
        familyId: String,
        issuedAt: Instant,
    ): String

    /**
     * Creates an access token for a user, role, and refresh-token family at [issuedAt],
     * optionally sender-constrained to [dpopJkt] via `cnf.jkt`.
     */
    fun generateAccessToken(
        userId: Long,
        role: String,
        familyId: String,
        issuedAt: Instant,
        dpopJkt: String?,
    ): String = generateAccessToken(userId = userId, role = role, familyId = familyId, issuedAt = issuedAt)

    /** Creates a refresh token at [issuedAt], capped by [familyExpiresAt] when supplied. */
    fun generateRefreshToken(
        userId: Long,
        issuedAt: Instant,
        familyExpiresAt: Instant? = null,
    ): GeneratedRefreshToken

    /**
     * Verifies a refresh token's signature and context, returning its user identifier or `null`.
     * Callers must validate expiry and revocation against the persisted session.
     */
    fun verifyAndGetUserIdFromRefreshToken(token: String): Long?

    /** Produces the one-way digest used to persist a token safely. */
    fun hashTokenForStorage(token: String): String

    /**
     * Produces ordered candidate storage digests for [rawToken] (active key first, followed by any
     * configured rotation keys without duplicates) for zero-downtime lookup across key rotation.
     */
    fun candidateTokenHashesForLookup(rawToken: String): List<String> = listOf(hashTokenForStorage(rawToken))
}

/** A signed refresh token paired with the exact expiry encoded in its JWT. */
data class GeneratedRefreshToken(
    /** The compact JWS refresh token. */
    val token: String,
    /** The exact expiry instant encoded in the token. */
    val expiresAt: Instant,
) {
    override fun toString(): String = "GeneratedRefreshToken(token=<redacted>, expiresAt=$expiresAt)"
}
