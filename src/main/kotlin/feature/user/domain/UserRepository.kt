/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain

import com.mozgobolt.feature.user.domain.model.ActiveSessionSummary
import com.mozgobolt.feature.user.domain.model.DriverContactInfo
import com.mozgobolt.feature.user.domain.model.PasswordResetToken
import com.mozgobolt.feature.user.domain.model.TokenValidationResult
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.UserContactInfo
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.domain.model.VerificationTokenRecord
import java.time.Instant

/** Persistence boundary for user accounts, authentication tokens, and verification state. */
@Suppress("TooManyFunctions", "ComplexInterface")
interface UserRepository {
    /** Finds the account associated with an email address. */
    suspend fun findUser(email: String): User?

    /** Finds an account by its identifier. */
    suspend fun findUserById(userId: Long): User?

    /** Returns visibility-filtered driver contact details keyed by user id. */
    suspend fun findContactInfosByIds(userIds: Collection<Long>): Map<Long, DriverContactInfo>

    /** Reads and locks the account row by email for a related mutation in the same transaction. */
    suspend fun findUserByEmailForUpdate(email: String): User?

    /** Reads and locks the current account row (`FOR NO KEY UPDATE`) for a non-delete mutation. */
    suspend fun findUserByIdForUpdate(userId: Long): User?

    /** Reads and locks the current account row (`FOR UPDATE`) for account deletion. */
    suspend fun findUserByIdForDelete(userId: Long): User? = findUserByIdForUpdate(userId)

    /** Returns the authoritative database time; call within the transaction that evaluates time-sensitive state. */
    suspend fun currentDatabaseTime(): Instant

    /** Deletes the account and returns whether a row was removed. */
    suspend fun deleteUser(userId: Long): Boolean

    /**
     * Removes up to [limit] expired refresh tokens and sufficiently old one-time tokens using
     * [databaseNow]; returns rows removed in this batch.
     */
    suspend fun purgeExpiredAuthenticationTokensBatch(
        databaseNow: Instant,
        oneTimeTokenRetentionCutoff: Instant,
        limit: Int = 1_000,
    ): Int = purgeExpiredAuthenticationTokens(databaseNow, oneTimeTokenRetentionCutoff)

    /**
     * Removes up to [limit] expired refresh tokens and sufficiently old one-time tokens while
     * excluding [excludeUserIds] under active legal holds.
     */
    suspend fun purgeExpiredAuthenticationTokensBatch(
        databaseNow: Instant,
        oneTimeTokenRetentionCutoff: Instant,
        limit: Int,
        excludeUserIds: Set<Long>,
    ): Int =
        purgeExpiredAuthenticationTokensBatch(
            databaseNow = databaseNow,
            oneTimeTokenRetentionCutoff = oneTimeTokenRetentionCutoff,
            limit = limit,
        )

    /**
     * Removes expired refresh tokens and sufficiently old one-time tokens using [databaseNow];
     * returns rows removed.
     */
    suspend fun purgeExpiredAuthenticationTokens(
        databaseNow: Instant,
        oneTimeTokenRetentionCutoff: Instant,
    ): Int

    /**
     * Atomically inserts a user, returning null when the normalized email already exists.
     * Database uniqueness, rather than a preceding lookup, resolves concurrent registrations.
     */
    suspend fun createUser(
        email: String,
        password: String,
        name: String,
        role: UserRole,
        phoneNumber: String? = null,
        whatsappNumber: String? = null,
        viberNumber: String? = null,
        messengerUsername: String? = null,
    ): User?

    /**
     * Stores a refresh token using its JWT expiry and the fixed expiry of its token family,
     * returning its persisted row identifier. Every token in the same family must retain the
     * same [familyExpiresAt], and [tokenExpiresAt] must not be after it.
     */
    suspend fun saveRefreshToken(
        userId: Long,
        token: String,
        familyId: String,
        tokenExpiresAt: Instant,
        familyExpiresAt: Instant,
    ): Long

    /** Stores a refresh token along with optional DPoP key binding and sanitized client metadata. */
    @Suppress("LongParameterList")
    suspend fun saveRefreshToken(
        userId: Long,
        token: String,
        familyId: String,
        tokenExpiresAt: Instant,
        familyExpiresAt: Instant,
        dpopJkt: String?,
        userAgentSummary: String?,
        lastUsedAt: Instant,
    ): Long =
        saveRefreshToken(
            userId = userId,
            token = token,
            familyId = familyId,
            tokenExpiresAt = tokenExpiresAt,
            familyExpiresAt = familyExpiresAt,
        )

    /** Links an explicitly rotated refresh token [tokenId] to its replacement [rotatedToTokenId] at [rotatedAt]. */
    suspend fun markRefreshTokenRotated(
        tokenId: Long,
        rotatedToTokenId: Long,
        rotatedAt: Instant,
    )

    /** Returns whether refresh token [tokenId] exists, is unrevoked, and is unexpired at [databaseNow]. */
    suspend fun isRefreshTokenActive(
        tokenId: Long,
        databaseNow: Instant,
    ): Boolean

    /** Validates a refresh token using PostgreSQL time and atomically revokes it when accepted. */
    suspend fun validateAndRevokeRefreshToken(
        userId: Long,
        token: String,
    ): TokenValidationResult

    /** Validates any candidate refresh token hash and atomically revokes it when accepted. */
    suspend fun validateAndRevokeRefreshToken(
        userId: Long,
        candidateTokenHashes: List<String>,
    ): TokenValidationResult {
        for (tokenHash in candidateTokenHashes.distinct()) {
            val result = validateAndRevokeRefreshToken(userId, tokenHash)
            if (result !is TokenValidationResult.NotFound) {
                return result
            }
        }
        return TokenValidationResult.NotFound
    }

    /**
     * Validates candidate refresh token hashes against an optional DPoP thumbprint [callerDpopJkt]
     * without revoking an active row on DPoP mismatch.
     */
    suspend fun validateAndRevokeRefreshToken(
        userId: Long,
        candidateTokenHashes: List<String>,
        callerDpopJkt: String?,
    ): TokenValidationResult = validateAndRevokeRefreshToken(userId, candidateTokenHashes)

    /** Lists active (unrevoked, unexpired) refresh-token families for [userId], ordered by `lastUsedAt DESC`. */
    suspend fun listActiveSessions(
        userId: Long,
        databaseNow: Instant,
        limit: Int = 100,
    ): List<ActiveSessionSummary> = emptyList()

    /** Revokes an active refresh-token family owned by [userId], returning `true` if any active row was revoked. */
    suspend fun revokeSessionFamilyForUser(
        userId: Long,
        familyId: String,
    ): Boolean = false

    /**
     * Returns the session `familyId` for any persisted refresh token owned by [userId] matching one of
     * [candidateTokenHashes] (including revoked or rotated rows), or `null` if no matching row exists.
     */
    suspend fun findRefreshTokenFamilyId(
        userId: Long,
        candidateTokenHashes: List<String>,
    ): String? = null

    /**
     * Returns the fixed expiry of [familyId] when it has an active refresh token at [databaseNow],
     * or `null` otherwise. [databaseNow] must come from [currentDatabaseTime] within this transaction.
     */
    suspend fun activeTokenFamilyExpiresAt(
        userId: Long,
        familyId: String,
        databaseNow: Instant,
    ): Instant?

    /**
     * Records a failed login and applies [lockUntil] when a lockout is warranted.
     * Derive [lockUntil] from [currentDatabaseTime] within the same transaction.
     */
    suspend fun recordFailedLogin(
        userId: Long,
        lockUntil: Instant?,
    )

    /** Persists explicit failed-login attempt count and lockout expiry for [userId]. */
    suspend fun updateLoginFailureState(
        userId: Long,
        failedAttempts: Int,
        lockedUntil: Instant?,
    )

    /** Clears the failed-login counter and any active lockout for the account. */
    suspend fun resetFailedLogins(userId: Long)

    /** Revokes every refresh token belonging to [familyId]. */
    suspend fun revokeTokenFamily(familyId: String)

    /** Revokes all refresh tokens belonging to [userId]. */
    suspend fun revokeAllTokensForUser(userId: Long)

    /** Revokes one refresh token without affecting its other family members. */
    suspend fun revokeSpecificRefreshToken(
        userId: Long,
        token: String,
    )

    /** Creates an email-verification token that expires at [expiresAt]. */
    suspend fun createVerificationToken(
        userId: Long,
        token: String,
        expiresAt: Instant,
    )

    /** Finds the record associated with a verification token. */
    suspend fun findVerificationToken(token: String): VerificationTokenRecord?

    /** Finds the record associated with any candidate verification token hash. */
    suspend fun findVerificationToken(candidateTokenHashes: List<String>): VerificationTokenRecord? {
        for (tokenHash in candidateTokenHashes.distinct()) {
            findVerificationToken(tokenHash)?.let { return it }
        }
        return null
    }

    /** Returns the creation timestamp of the most recent verification token issued for [userId], if any. */
    suspend fun latestVerificationTokenCreatedAt(userId: Long): Instant?

    /** Marks a verification token as used and reports whether it was updated. */
    suspend fun markTokenUsed(tokenId: Long): Boolean

    /** Marks the account's email address as verified. */
    suspend fun markEmailVerified(userId: Long)

    /** Invalidates all outstanding email-verification tokens for the account. */
    suspend fun invalidateVerificationTokens(userId: Long)

    /** Creates a password-reset token that expires at [expiresAt]. */
    suspend fun createPasswordResetToken(
        userId: Long,
        token: String,
        expiresAt: Instant,
    )

    /** Finds the record associated with a password-reset token. */
    suspend fun findPasswordResetToken(token: String): PasswordResetToken?

    /** Finds the record associated with any candidate password-reset token hash. */
    suspend fun findPasswordResetToken(candidateTokenHashes: List<String>): PasswordResetToken? {
        if (candidateTokenHashes.size == 1) {
            return findPasswordResetToken(candidateTokenHashes.single())
        }
        for (tokenHash in candidateTokenHashes.distinct()) {
            findPasswordResetToken(tokenHash)?.let { return it }
        }
        return null
    }

    /** Returns the creation timestamp of the most recent password-reset token issued for [userId], if any. */
    suspend fun latestPasswordResetTokenCreatedAt(userId: Long): Instant? = null

    /** Marks a password-reset token as used at [usedAt]. */
    suspend fun markPasswordResetTokenUsed(
        tokenId: Long,
        usedAt: Instant,
    ): Boolean

    /** Invalidates all outstanding password-reset tokens for the account. */
    suspend fun invalidatePasswordResetTokens(userId: Long)

    /** Replaces the account's stored password hash. */
    suspend fun updatePassword(
        userId: Long,
        newPasswordHash: String,
    )

    /** Replaces the account's contact details when its version matches [expectedVersion]. */
    suspend fun updateContactInfo(
        userId: Long,
        contactInfo: UserContactInfo,
        expectedVersion: Long,
    ): Boolean
}
