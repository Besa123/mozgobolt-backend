/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.repository

import com.mozgobolt.core.database.DEFAULT_PURGE_BATCH_SIZE
import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.core.database.deleteChunkedBatchByLongId
import com.mozgobolt.core.database.drainChunkedDeletes
import com.mozgobolt.feature.user.data.database.EmailVerificationTokensTable
import com.mozgobolt.feature.user.data.database.PasswordResetTokensTable
import com.mozgobolt.feature.user.data.database.RefreshTokensTable
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.data.mapper.toUser
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.model.ActiveSessionSummary
import com.mozgobolt.feature.user.domain.model.DriverContactInfo
import com.mozgobolt.feature.user.domain.model.PasswordResetToken
import com.mozgobolt.feature.user.domain.model.TokenValidationResult
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.UserContactInfo
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.domain.model.VerificationTokenRecord
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant
import java.util.Locale

private val USER_COLUMNS =
    listOf(
        UsersTable.id,
        UsersTable.email,
        UsersTable.name,
        UsersTable.passwordHash,
        UsersTable.role,
        UsersTable.phoneNumber,
        UsersTable.phoneNumberVisible,
        UsersTable.whatsappNumber,
        UsersTable.whatsappVisible,
        UsersTable.viberNumber,
        UsersTable.viberVisible,
        UsersTable.messengerUsername,
        UsersTable.messengerVisible,
        UsersTable.failedLoginAttempts,
        UsersTable.lockedUntil,
        UsersTable.isEmailVerified,
        UsersTable.processingRestrictionState,
        UsersTable.version,
    )

private val VERIFICATION_TOKEN_COLUMNS =
    listOf(
        EmailVerificationTokensTable.id,
        EmailVerificationTokensTable.userId,
        EmailVerificationTokensTable.token,
        EmailVerificationTokensTable.expiresAt,
        EmailVerificationTokensTable.used,
    )

private val PASSWORD_RESET_TOKEN_COLUMNS =
    listOf(
        PasswordResetTokensTable.id,
        PasswordResetTokensTable.userId,
        PasswordResetTokensTable.token,
        PasswordResetTokensTable.expiresAt,
        PasswordResetTokensTable.used,
        PasswordResetTokensTable.usedAt,
        PasswordResetTokensTable.createdAt,
    )

private val DRIVER_CONTACT_INFO_COLUMNS =
    listOf(
        UsersTable.id,
        UsersTable.name,
        UsersTable.phoneNumber,
        UsersTable.phoneNumberVisible,
        UsersTable.whatsappNumber,
        UsersTable.whatsappVisible,
        UsersTable.viberNumber,
        UsersTable.viberVisible,
        UsersTable.messengerUsername,
        UsersTable.messengerVisible,
    )

internal data class NewRefreshTokenRecord(
    val userId: Long,
    val token: String,
    val familyId: String,
    val tokenExpiresAt: Instant,
    val familyExpiresAt: Instant,
    val dpopJkt: String?,
    val userAgentSummary: String?,
    val lastUsedAt: Instant,
) {
    override fun toString(): String =
        "NewRefreshTokenRecord(userId=$userId, token=<redacted>, familyId=$familyId, " +
            "tokenExpiresAt=$tokenExpiresAt, familyExpiresAt=$familyExpiresAt, " +
            "dpopJkt=${dpopJkt ?: "<none>"}, userAgentSummary=${userAgentSummary ?: "<none>"}, " +
            "lastUsedAt=$lastUsedAt)"
}

class UserRepositoryI : UserRepository {
    override suspend fun findUser(email: String): User? =
        UsersTable
            .select(USER_COLUMNS)
            .where { UsersTable.email.lowerCase() eq email.lowercase(Locale.ROOT) }
            .singleOrNull()
            ?.toUser()

    override suspend fun findUserById(userId: Long): User? =
        UsersTable
            .select(USER_COLUMNS)
            .where { UsersTable.id eq userId }
            .singleOrNull()
            ?.toUser()

    override suspend fun findContactInfosByIds(userIds: Collection<Long>): Map<Long, DriverContactInfo> {
        val distinctIds = userIds.toSet()
        if (distinctIds.isEmpty()) return emptyMap()
        return UsersTable
            .select(DRIVER_CONTACT_INFO_COLUMNS)
            .where { UsersTable.id inList distinctIds }
            .associate { row -> row[UsersTable.id].value to row.toDriverContactInfo() }
    }

    override suspend fun findUserByEmailForUpdate(email: String): User? =
        UsersTable
            .select(USER_COLUMNS)
            .where { UsersTable.email.lowerCase() eq email.lowercase(Locale.ROOT) }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
            .singleOrNull()
            ?.toUser()

    override suspend fun findUserByIdForUpdate(userId: Long): User? =
        UsersTable
            .select(USER_COLUMNS)
            .where { UsersTable.id eq userId }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
            .singleOrNull()
            ?.toUser()

    override suspend fun findUserByIdForDelete(userId: Long): User? =
        UsersTable
            .select(USER_COLUMNS)
            .where { UsersTable.id eq userId }
            .forUpdate(ForUpdateOption.PostgreSQL.ForUpdate())
            .singleOrNull()
            ?.toUser()

    override suspend fun currentDatabaseTime(): Instant = PostgresDatabaseClock.now()

    override suspend fun deleteUser(userId: Long): Boolean = UsersTable.deleteWhere { UsersTable.id eq userId } == 1

    override suspend fun purgeExpiredAuthenticationTokensBatch(
        databaseNow: Instant,
        oneTimeTokenRetentionCutoff: Instant,
        limit: Int,
    ): Int =
        purgeExpiredAuthenticationTokensInChunks(
            databaseNow = databaseNow,
            oneTimeTokenRetentionCutoff = oneTimeTokenRetentionCutoff,
            limit = limit,
            excludeUserIds = emptySet(),
        )

    override suspend fun purgeExpiredAuthenticationTokensBatch(
        databaseNow: Instant,
        oneTimeTokenRetentionCutoff: Instant,
        limit: Int,
        excludeUserIds: Set<Long>,
    ): Int =
        purgeExpiredAuthenticationTokensInChunks(
            databaseNow = databaseNow,
            oneTimeTokenRetentionCutoff = oneTimeTokenRetentionCutoff,
            limit = limit,
            excludeUserIds = excludeUserIds,
        )

    override suspend fun purgeExpiredAuthenticationTokens(
        databaseNow: Instant,
        oneTimeTokenRetentionCutoff: Instant,
    ): Int =
        drainChunkedDeletes(DEFAULT_PURGE_BATCH_SIZE) {
            purgeExpiredAuthenticationTokensBatch(
                databaseNow = databaseNow,
                oneTimeTokenRetentionCutoff = oneTimeTokenRetentionCutoff,
                limit = DEFAULT_PURGE_BATCH_SIZE,
            )
        }

    override suspend fun createUser(
        email: String,
        password: String,
        name: String,
        role: UserRole,
        phoneNumber: String?,
        whatsappNumber: String?,
        viberNumber: String?,
        messengerUsername: String?,
    ): User? {
        val inserted =
            UsersTable
                .insertIgnore {
                    it[UsersTable.email] = email
                    it[UsersTable.name] = name
                    it[UsersTable.passwordHash] = password
                    it[UsersTable.role] = role
                    it[UsersTable.phoneNumber] = phoneNumber
                    it[UsersTable.whatsappNumber] = whatsappNumber
                    it[UsersTable.viberNumber] = viberNumber
                    it[UsersTable.messengerUsername] = messengerUsername
                }.insertedCount

        return inserted.takeIf { it > 0 }?.let {
            UsersTable
                .select(USER_COLUMNS)
                .where { UsersTable.email eq email }
                .single()
                .toUser()
        }
    }

    override suspend fun saveRefreshToken(
        userId: Long,
        token: String,
        familyId: String,
        tokenExpiresAt: Instant,
        familyExpiresAt: Instant,
    ): Long =
        saveRefreshToken(
            userId = userId,
            token = token,
            familyId = familyId,
            tokenExpiresAt = tokenExpiresAt,
            familyExpiresAt = familyExpiresAt,
            dpopJkt = null,
            userAgentSummary = null,
            lastUsedAt = PostgresDatabaseClock.now(),
        )

    @Suppress("LongParameterList")
    override suspend fun saveRefreshToken(
        userId: Long,
        token: String,
        familyId: String,
        tokenExpiresAt: Instant,
        familyExpiresAt: Instant,
        dpopJkt: String?,
        userAgentSummary: String?,
        lastUsedAt: Instant,
    ): Long =
        insertRefreshTokenDsl(
            NewRefreshTokenRecord(
                userId = userId,
                token = token,
                familyId = familyId,
                tokenExpiresAt = tokenExpiresAt,
                familyExpiresAt = familyExpiresAt,
                dpopJkt = dpopJkt,
                userAgentSummary = userAgentSummary,
                lastUsedAt = lastUsedAt,
            ),
        )

    override suspend fun markRefreshTokenRotated(
        tokenId: Long,
        rotatedToTokenId: Long,
        rotatedAt: Instant,
    ) {
        markRefreshTokenRotatedDsl(tokenId, rotatedToTokenId, rotatedAt)
    }

    override suspend fun isRefreshTokenActive(
        tokenId: Long,
        databaseNow: Instant,
    ): Boolean = isRefreshTokenActiveDsl(tokenId, databaseNow)

    override suspend fun validateAndRevokeRefreshToken(
        userId: Long,
        token: String,
    ): TokenValidationResult = validateAndRevokeRefreshToken(userId, listOf(token))

    override suspend fun validateAndRevokeRefreshToken(
        userId: Long,
        candidateTokenHashes: List<String>,
    ): TokenValidationResult = validateAndRevokeRefreshTokenDsl(userId, candidateTokenHashes, callerDpopJkt = null)

    override suspend fun validateAndRevokeRefreshToken(
        userId: Long,
        candidateTokenHashes: List<String>,
        callerDpopJkt: String?,
    ): TokenValidationResult = validateAndRevokeRefreshTokenDsl(userId, candidateTokenHashes, callerDpopJkt)

    override suspend fun listActiveSessions(
        userId: Long,
        databaseNow: Instant,
        limit: Int,
    ): List<ActiveSessionSummary> = listActiveSessionsDsl(userId, databaseNow, limit)

    override suspend fun revokeSessionFamilyForUser(
        userId: Long,
        familyId: String,
    ): Boolean = revokeSessionFamilyForUserDsl(userId, familyId)

    override suspend fun findRefreshTokenFamilyId(
        userId: Long,
        candidateTokenHashes: List<String>,
    ): String? = findRefreshTokenFamilyIdDsl(userId, candidateTokenHashes)

    override suspend fun activeTokenFamilyExpiresAt(
        userId: Long,
        familyId: String,
        databaseNow: Instant,
    ): Instant? = activeTokenFamilyExpiresAtDsl(userId, familyId, databaseNow)

    override suspend fun recordFailedLogin(
        userId: Long,
        lockUntil: Instant?,
    ) {
        UsersTable.update(where = { UsersTable.id eq userId }) {
            it[failedLoginAttempts] = failedLoginAttempts + 1
            it[UsersTable.lockedUntil] = lockUntil
        }
    }

    override suspend fun updateLoginFailureState(
        userId: Long,
        failedAttempts: Int,
        lockedUntil: Instant?,
    ) {
        UsersTable.update(where = { UsersTable.id eq userId }) {
            it[failedLoginAttempts] = failedAttempts
            it[UsersTable.lockedUntil] = lockedUntil
        }
    }

    override suspend fun resetFailedLogins(userId: Long) {
        UsersTable.update(where = { UsersTable.id eq userId }) {
            it[failedLoginAttempts] = 0
            it[lockedUntil] = null
        }
    }

    override suspend fun revokeTokenFamily(familyId: String) {
        RefreshTokensTable.update(
            where = { RefreshTokensTable.familyId eq familyId },
        ) {
            it[isRevoked] = true
        }
    }

    override suspend fun revokeAllTokensForUser(userId: Long) {
        RefreshTokensTable.update(
            where = { RefreshTokensTable.userId eq userId },
        ) {
            it[isRevoked] = true
        }
    }

    override suspend fun revokeSpecificRefreshToken(
        userId: Long,
        token: String,
    ) {
        RefreshTokensTable.update(
            where = { (RefreshTokensTable.userId eq userId) and (RefreshTokensTable.token eq token) },
        ) {
            it[isRevoked] = true
        }
    }

    override suspend fun createVerificationToken(
        userId: Long,
        token: String,
        expiresAt: Instant,
    ) {
        val createdAt = PostgresDatabaseClock.now()
        EmailVerificationTokensTable.insert {
            it[EmailVerificationTokensTable.userId] = userId
            it[EmailVerificationTokensTable.token] = token
            it[EmailVerificationTokensTable.expiresAt] = expiresAt
            it[EmailVerificationTokensTable.createdAt] = createdAt
        }
    }

    override suspend fun findVerificationToken(token: String): VerificationTokenRecord? =
        EmailVerificationTokensTable
            .select(VERIFICATION_TOKEN_COLUMNS)
            .where { EmailVerificationTokensTable.token eq token }
            .singleOrNull()
            ?.toVerificationTokenRecord()

    override suspend fun findVerificationToken(candidateTokenHashes: List<String>): VerificationTokenRecord? {
        val distinctHashes = candidateTokenHashes.distinct()
        return when {
            distinctHashes.isEmpty() -> null
            distinctHashes.size == 1 -> findVerificationToken(distinctHashes.single())
            else -> findVerificationTokenInList(distinctHashes)
        }
    }

    override suspend fun latestVerificationTokenCreatedAt(userId: Long): Instant? =
        EmailVerificationTokensTable
            .select(EmailVerificationTokensTable.createdAt)
            .where { EmailVerificationTokensTable.userId eq userId }
            .orderBy(
                EmailVerificationTokensTable.createdAt to SortOrder.DESC,
                EmailVerificationTokensTable.id to SortOrder.DESC,
            ).limit(1)
            .singleOrNull()
            ?.get(EmailVerificationTokensTable.createdAt)

    override suspend fun markTokenUsed(tokenId: Long): Boolean {
        val updated =
            EmailVerificationTokensTable.update(
                where = {
                    (EmailVerificationTokensTable.id eq tokenId) and
                        (EmailVerificationTokensTable.used eq false)
                },
            ) {
                it[used] = true
            }
        return updated > 0
    }

    override suspend fun markEmailVerified(userId: Long) {
        UsersTable.update(where = { UsersTable.id eq userId }) {
            it[isEmailVerified] = true
            it[version] = UsersTable.version + 1L
        }
    }

    override suspend fun invalidateVerificationTokens(userId: Long) {
        EmailVerificationTokensTable.update(
            where = { EmailVerificationTokensTable.userId eq userId },
        ) {
            it[used] = true
        }
    }

    override suspend fun createPasswordResetToken(
        userId: Long,
        token: String,
        expiresAt: Instant,
    ) {
        val createdAt = PostgresDatabaseClock.now()
        PasswordResetTokensTable.insert {
            it[PasswordResetTokensTable.userId] = userId
            it[PasswordResetTokensTable.token] = token
            it[PasswordResetTokensTable.expiresAt] = expiresAt
            it[PasswordResetTokensTable.createdAt] = createdAt
        }
    }

    override suspend fun findPasswordResetToken(token: String): PasswordResetToken? =
        PasswordResetTokensTable
            .select(PASSWORD_RESET_TOKEN_COLUMNS)
            .where { PasswordResetTokensTable.token eq token }
            .singleOrNull()
            ?.toPasswordResetToken()

    override suspend fun findPasswordResetToken(candidateTokenHashes: List<String>): PasswordResetToken? {
        val distinctHashes = candidateTokenHashes.distinct()
        return when {
            distinctHashes.isEmpty() -> null
            distinctHashes.size == 1 -> findPasswordResetToken(distinctHashes.single())
            else -> findPasswordResetTokenInList(distinctHashes)
        }
    }

    override suspend fun latestPasswordResetTokenCreatedAt(userId: Long): Instant? =
        PasswordResetTokensTable
            .select(PasswordResetTokensTable.createdAt)
            .where { PasswordResetTokensTable.userId eq userId }
            .orderBy(
                PasswordResetTokensTable.createdAt to SortOrder.DESC,
                PasswordResetTokensTable.id to SortOrder.DESC,
            ).limit(1)
            .singleOrNull()
            ?.get(PasswordResetTokensTable.createdAt)

    override suspend fun markPasswordResetTokenUsed(
        tokenId: Long,
        usedAt: Instant,
    ): Boolean {
        val updated =
            PasswordResetTokensTable.update(
                where = {
                    (PasswordResetTokensTable.id eq tokenId) and
                        (PasswordResetTokensTable.used eq false)
                },
            ) {
                it[used] = true
                it[PasswordResetTokensTable.usedAt] = usedAt
            }
        return updated > 0
    }

    override suspend fun invalidatePasswordResetTokens(userId: Long) {
        PasswordResetTokensTable.update(
            where = { PasswordResetTokensTable.userId eq userId },
        ) {
            it[used] = true
        }
    }

    override suspend fun updatePassword(
        userId: Long,
        newPasswordHash: String,
    ) {
        UsersTable.update(where = { UsersTable.id eq userId }) {
            it[passwordHash] = newPasswordHash
        }
    }

    override suspend fun updateContactInfo(
        userId: Long,
        contactInfo: UserContactInfo,
        expectedVersion: Long,
    ): Boolean {
        val updated =
            UsersTable.update(
                where = { (UsersTable.id eq userId) and (UsersTable.version eq expectedVersion) },
            ) {
                it[phoneNumber] = contactInfo.phoneNumber
                it[phoneNumberVisible] = contactInfo.phoneNumberVisible
                it[whatsappNumber] = contactInfo.whatsappNumber
                it[whatsappVisible] = contactInfo.whatsappVisible
                it[viberNumber] = contactInfo.viberNumber
                it[viberVisible] = contactInfo.viberVisible
                it[messengerUsername] = contactInfo.messengerUsername
                it[messengerVisible] = contactInfo.messengerVisible
                it[version] = expectedVersion + 1L
            }
        return updated > 0
    }
}

private fun purgeExpiredAuthenticationTokensInChunks(
    databaseNow: Instant,
    oneTimeTokenRetentionCutoff: Instant,
    limit: Int,
    excludeUserIds: Set<Long>,
): Int {
    require(limit > 0) { "Authentication token purge limit must be positive, got $limit" }
    val targets =
        listOf<Pair<LongIdTable, () -> Op<Boolean>>>(
            RefreshTokensTable to {
                val base = RefreshTokensTable.familyExpiresAt lessEq databaseNow
                if (excludeUserIds.isEmpty()) base else base and (RefreshTokensTable.userId notInList excludeUserIds)
            },
            EmailVerificationTokensTable to {
                val base = EmailVerificationTokensTable.expiresAt less oneTimeTokenRetentionCutoff
                if (excludeUserIds.isEmpty()) {
                    base
                } else {
                    base and (EmailVerificationTokensTable.userId notInList excludeUserIds)
                }
            },
            PasswordResetTokensTable to {
                val base = PasswordResetTokensTable.expiresAt less oneTimeTokenRetentionCutoff
                if (excludeUserIds.isEmpty()) {
                    base
                } else {
                    base and (PasswordResetTokensTable.userId notInList excludeUserIds)
                }
            },
        )
    var totalDeleted = 0
    for ((table, condition) in targets) {
        val remaining = limit - totalDeleted
        if (remaining <= 0) break
        totalDeleted += deleteChunkedBatchByLongId(table = table, batchLimit = remaining, condition = condition)
    }
    return totalDeleted
}

private fun ResultRow.toDriverContactInfo(): DriverContactInfo =
    DriverContactInfo(
        displayName = this[UsersTable.name],
        phoneNumber = this[UsersTable.phoneNumber].takeIf { this[UsersTable.phoneNumberVisible] },
        whatsappNumber = this[UsersTable.whatsappNumber].takeIf { this[UsersTable.whatsappVisible] },
        viberNumber = this[UsersTable.viberNumber].takeIf { this[UsersTable.viberVisible] },
        messengerUsername = this[UsersTable.messengerUsername].takeIf { this[UsersTable.messengerVisible] },
    )

private fun findVerificationTokenInList(hashes: List<String>): VerificationTokenRecord? =
    EmailVerificationTokensTable
        .select(VERIFICATION_TOKEN_COLUMNS)
        .where { EmailVerificationTokensTable.token inList hashes }
        .firstOrNull()
        ?.toVerificationTokenRecord()

private fun findPasswordResetTokenInList(hashes: List<String>): PasswordResetToken? =
    PasswordResetTokensTable
        .select(PASSWORD_RESET_TOKEN_COLUMNS)
        .where { PasswordResetTokensTable.token inList hashes }
        .firstOrNull()
        ?.toPasswordResetToken()

private fun ResultRow.toVerificationTokenRecord(): VerificationTokenRecord =
    VerificationTokenRecord(
        id = this[EmailVerificationTokensTable.id].value,
        userId = this[EmailVerificationTokensTable.userId].value,
        token = this[EmailVerificationTokensTable.token],
        expiresAt = this[EmailVerificationTokensTable.expiresAt],
        used = this[EmailVerificationTokensTable.used],
    )

private fun ResultRow.toPasswordResetToken(): PasswordResetToken =
    PasswordResetToken(
        id = this[PasswordResetTokensTable.id].value,
        userId = this[PasswordResetTokensTable.userId].value,
        token = this[PasswordResetTokensTable.token],
        expiresAt = this[PasswordResetTokensTable.expiresAt],
        used = this[PasswordResetTokensTable.used],
        usedAt = this[PasswordResetTokensTable.usedAt],
        createdAt = this[PasswordResetTokensTable.createdAt],
    )
