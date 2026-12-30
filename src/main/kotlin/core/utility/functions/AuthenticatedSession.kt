/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.utility.functions

import com.mozgobolt.core.domain.security.AuthConstants
import com.mozgobolt.core.domain.security.AuthConstants.CLAIM_TOKEN_FAMILY_ID
import com.mozgobolt.core.routing.dto.response.respondProblem
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import java.time.Instant

/** Authenticated JWT session claims extracted from an already-validated principal. */
data class AuthenticatedSession(
    /** Authenticated user identifier from the JWT `userId` claim. */
    val userId: Long,
    /** Refresh-token family identifier from the JWT `familyId` claim. */
    val familyId: String,
    /** Access-token expiration instant. */
    val expiresAt: Instant,
)

/** Responds with the project's standard machine-readable authentication error envelope. */
@Suppress("SuspendFunWithCoroutineScopeReceiver")
suspend fun ApplicationCall.respondUnauthorized() {
    respondProblem(status = HttpStatusCode.Unauthorized, code = "UNAUTHORIZED")
}

/** Returns the authenticated user's identifier from the JWT principal. */
fun ApplicationCall.currentUserIdOrNull(): Long? =
    principal<JWTPrincipal>()?.run { payload.getClaim(AuthConstants.CLAIM_USER_ID)?.asLong() }

/** Returns the authenticated refresh-token family identifier, if present. */
fun ApplicationCall.currentTokenFamilyIdOrNull(): String? =
    principal<JWTPrincipal>()?.run {
        payload.getClaim(CLAIM_TOKEN_FAMILY_ID).asString()?.takeIf(String::isNotBlank)
    }

/** Returns the authenticated JWT's expiry, if present. */
fun ApplicationCall.currentJwtExpiresAtOrNull(): Instant? = principal<JWTPrincipal>()?.run { expiresAt?.toInstant() }

/** Returns the authenticated user's role claim, if present. */
fun ApplicationCall.currentUserRoleOrNull(): String? =
    principal<JWTPrincipal>()?.run { payload.getClaim(AuthConstants.CLAIM_USER_ROLE)?.asString() }

/** Returns the authenticated session claims when all required JWT claims are present. */
fun ApplicationCall.currentSessionOrNull(): AuthenticatedSession? {
    val userId = currentUserIdOrNull() ?: return null
    val familyId = currentTokenFamilyIdOrNull() ?: return null
    val expiresAt = currentJwtExpiresAtOrNull() ?: return null
    return AuthenticatedSession(userId = userId, familyId = familyId, expiresAt = expiresAt)
}

/** Extracts the authenticated user ID, responding with `401 UNAUTHORIZED` when absent. */
@Suppress("SuspendFunWithCoroutineScopeReceiver")
suspend fun ApplicationCall.requireUserId(): Long? {
    val userId = currentUserIdOrNull()
    if (userId == null) {
        respondUnauthorized()
    }
    return userId
}

/** Extracts the authenticated session claims, responding with `401 UNAUTHORIZED` when absent. */
@Suppress("SuspendFunWithCoroutineScopeReceiver")
suspend fun ApplicationCall.requireSession(): AuthenticatedSession? {
    val session = currentSessionOrNull()
    if (session == null) {
        respondUnauthorized()
    }
    return session
}
