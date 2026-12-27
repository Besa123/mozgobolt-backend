/*
 * SPDX-License-Identifier: Apache-2.0
 */

// These are JWT claim names and token-type values, not credential material.
@file:Suppress("HardcodedCredentials")

package com.mozgobolt.core.domain.security

/** JWT claim names, token types, and the protected authentication provider name. */
object AuthConstants {
    /** JWT claim containing the user's identifier. */
    const val CLAIM_USER_ID = "userId"

    /** JWT claim containing the user's role. */
    const val CLAIM_USER_ROLE = "role"

    /** JWT claim identifying the token type. */
    const val CLAIM_TOKEN_TYPE = "type"

    /** JWT claim containing the refresh-token family identifier. */
    const val CLAIM_TOKEN_FAMILY_ID = "sid"

    /** Claim value identifying an access token. */
    const val TOKEN_TYPE_ACCESS = "access"

    /** Claim value identifying a refresh token. */
    const val TOKEN_TYPE_REFRESH = "refresh"

    /** Ktor authentication provider used by protected routes. */
    const val PROTECT_ENDPOINT_JWT = "auth-jwt"

    /** Authorization scheme for bearer access tokens. */
    const val SCHEME_BEARER = "Bearer"

    /** HTTP header carrying a client-generated DPoP proof JWT (RFC 9449). */
    const val HEADER_DPOP = "DPoP"

    /** Authorization scheme for sender-constrained DPoP access tokens (RFC 9449). */
    const val SCHEME_DPOP = "DPoP"

    /** JWT confirmation claim holding proof-of-possession key metadata (RFC 7800 / RFC 9449). */
    const val CLAIM_CNF = "cnf"

    /** Confirmation member holding the RFC 7638 JWK SHA-256 thumbprint (`jkt`). */
    const val CLAIM_JKT = "jkt"
}
