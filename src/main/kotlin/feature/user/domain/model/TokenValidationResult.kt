/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain.model

import java.security.MessageDigest
import java.time.Instant

sealed interface TokenValidationResult {
    data class Valid(
        val familyId: String,
        val familyExpiresAt: Instant,
        val tokenId: Long = 0L,
        val dpopJkt: String? = null,
    ) : TokenValidationResult

    data class AlreadyRevoked(
        val familyId: String,
        val rotatedAt: Instant? = null,
        val rotatedToTokenId: Long? = null,
        val dpopJkt: String? = null,
    ) : TokenValidationResult

    /** Token row is active, but the caller's DPoP key thumbprint did not match the family's binding. */
    data object DpopMismatch : TokenValidationResult

    data object NotFound : TokenValidationResult
}

/** Constant-time comparison of optional DPoP JWK thumbprints (unbound matches only unbound). */
internal fun isDpopBindingMatch(
    storedDpopJkt: String?,
    callerDpopJkt: String?,
): Boolean {
    if (storedDpopJkt == null) return callerDpopJkt == null
    if (callerDpopJkt == null) return false
    return MessageDigest.isEqual(
        storedDpopJkt.toByteArray(Charsets.US_ASCII),
        callerDpopJkt.toByteArray(Charsets.US_ASCII),
    )
}
