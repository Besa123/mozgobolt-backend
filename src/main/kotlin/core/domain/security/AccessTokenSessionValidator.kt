/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.security

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.time.Instant
import kotlin.time.Duration

/**
 * Resolves access-token validity against the authoritative session store.
 *
 * A non-null result is the positive lifetime remaining at the store's time snapshot, capped by
 * both the JWT expiry and its active refresh-family expiry. `null` means expired or inactive.
 */
fun interface AccessTokenSessionValidator {
    /** Returns the remaining lifetime for [familyId] of [userId], or `null` if inactive/expired. */
    suspend fun remainingValidity(
        userId: Long,
        familyId: String,
        expiresAt: Instant,
    ): Duration?

    /** Reports whether [remainingValidity] is non-null for this session snapshot. */
    suspend fun isActive(
        userId: Long,
        familyId: String,
        expiresAt: Instant,
    ): Boolean = remainingValidity(userId, familyId, expiresAt) != null

    /** Emits when this user or token family is immediately revoked (logout / account deletion). */
    fun revocationEventsFor(
        userId: Long,
        familyId: String,
    ): Flow<Unit> = emptyFlow()
}
