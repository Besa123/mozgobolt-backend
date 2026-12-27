/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain

import com.mozgobolt.feature.user.domain.model.UserMfaRecord
import java.time.Instant

/** Persistence boundary for user TOTP secrets and single-use MFA recovery codes. */
interface UserMfaRepository {
    /** Returns the TOTP enrollment and anti-replay state for [userId], or `null` when absent. */
    suspend fun findMfaRecord(userId: Long): UserMfaRecord?

    /** Stages an encrypted pending TOTP secret on [userId] prior to confirmation. */
    suspend fun stagePendingTotpSecret(
        userId: Long,
        encryptedSecret: String,
    )

    /** Activates TOTP for [userId] at [enabledAt] with [initialStep] and clears any pending secret. */
    suspend fun activateTotp(
        userId: Long,
        encryptedSecret: String,
        enabledAt: Instant,
        initialStep: Long,
    )

    /** Clears all TOTP columns on [userId] and deletes its stored recovery codes. */
    suspend fun disableTotp(userId: Long)

    /** Persists the latest accepted TOTP time step [step] for monotonic anti-replay enforcement. */
    suspend fun updateLastUsedTotpStep(
        userId: Long,
        step: Long,
    )

    /** Replaces all stored MFA recovery code hashes for [userId] with [codeHashes] stamped at [createdAt]. */
    suspend fun replaceRecoveryCodes(
        userId: Long,
        codeHashes: List<String>,
        createdAt: Instant,
    )

    /**
     * Atomically marks an unused recovery code matching [candidateHashes] for [userId] as used at [usedAt],
     * returning `true` when exactly one unused row was consumed.
     */
    suspend fun consumeRecoveryCode(
        userId: Long,
        candidateHashes: List<String>,
        usedAt: Instant,
    ): Boolean
}
