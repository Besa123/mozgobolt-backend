/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.repository

import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.feature.user.data.database.EmailVerificationTokenEntity
import com.mozgobolt.feature.user.data.database.EmailVerificationTokensTable
import com.mozgobolt.feature.user.data.database.PasswordResetTokenEntity
import com.mozgobolt.feature.user.data.database.PasswordResetTokensTable
import com.mozgobolt.feature.user.data.database.RefreshTokenEntity
import com.mozgobolt.feature.user.data.database.RefreshTokensTable
import com.mozgobolt.feature.user.data.database.UserEntity
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.data.mapper.toUser
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.model.PasswordResetToken
import com.mozgobolt.feature.user.domain.model.TokenValidationResult
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.UserContactInfo
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.domain.model.VerificationTokenRecord
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.booleanLiteral
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant
import java.util.Locale

@Suppress("TooManyFunctions")
class UserRepositoryI : UserRepository {
    override suspend fun findUser(email: String): User? =
        UsersTable
            .selectAll()
            .where { UsersTable.email eq email }
            .singleOrNull()
            ?.toUser()

    override suspend fun findUserById(userId: Long): User? =
        UsersTable
            .selectAll()
            .where { UsersTable.id eq userId }
            .singleOrNull()
            ?.toUser()

    override suspend fun findUserByEmailForUpdate(email: String): User? =
        UsersTable
            .selectAll()
            .where { UsersTable.email.lowerCase() eq email.lowercase(Locale.ROOT) }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
            .singleOrNull()
            ?.toUser()

    override suspend fun findUserByIdForUpdate(userId: Long): User? =
        UsersTable
            .selectAll()
            .where { UsersTable.id eq userId }
            .forUpdate()
            .singleOrNull()
            ?.toUser()

    override suspend fun currentDatabaseTime(): Instant = PostgresDatabaseClock.now()

    override suspend fun deleteUser(userId: Long): Boolean = UsersTable.deleteWhere { UsersTable.id eq userId } == 1

    @Suppress("SqlInjection")
    override suspend fun purgeExpiredAuthenticationTokens(
        databaseNow: Instant,
        oneTimeTokenRetentionCutoff: Instant,
    ): Int =
        RefreshTokensTable.deleteWhere { RefreshTokensTable.familyExpiresAt lessEq databaseNow } +
            EmailVerificationTokensTable.deleteWhere {
                EmailVerificationTokensTable.expiresAt less oneTimeTokenRetentionCutoff
            } +
            PasswordResetTokensTable.deleteWhere {
                PasswordResetTokensTable.expiresAt less oneTimeTokenRetentionCutoff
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
                .selectAll()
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
    ) {
        require(tokenExpiresAt <= familyExpiresAt) {
            "Refresh-token expiry must not exceed its family expiry"
        }

        RefreshTokenEntity.new {
            this.user = UserEntity[userId]
            this.token = token
            this.familyId = familyId
            this.createdAt = PostgresDatabaseClock.now()
            this.expiresAt = tokenExpiresAt
            this.familyExpiresAt = familyExpiresAt
        }
    }

    override suspend fun validateAndRevokeRefreshToken(
        userId: Long,
        token: String,
    ): TokenValidationResult = validateAndRevokeRefreshToken(userId, listOf(token))

    @Suppress("ReturnCount")
    override suspend fun validateAndRevokeRefreshToken(
        userId: Long,
        candidateTokenHashes: List<String>,
    ): TokenValidationResult {
        val distinctHashes = candidateTokenHashes.distinct()
        if (distinctHashes.isEmpty()) return TokenValidationResult.NotFound

        val now = PostgresDatabaseClock.now()
        val tokenCondition =
            if (distinctHashes.size == 1) {
                RefreshTokensTable.token eq distinctHashes.single()
            } else {
                RefreshTokensTable.token inList distinctHashes
            }
        val tokenRow =
            RefreshTokenEntity
                .find { (RefreshTokensTable.userId eq userId) and tokenCondition }
                .firstOrNull()
                ?: return TokenValidationResult.NotFound

        val isTokenAndFamilyUnexpired =
            tokenRow.expiresAt.isAfter(now) && tokenRow.familyExpiresAt.isAfter(now)
        if (!isTokenAndFamilyUnexpired) {
            return TokenValidationResult.NotFound
        }

        if (tokenRow.isRevoked) {
            return TokenValidationResult.AlreadyRevoked(familyId = tokenRow.familyId)
        }

        val updated =
            RefreshTokensTable.update(
                where = {
                    (RefreshTokensTable.id eq tokenRow.id.value) and
                        (RefreshTokensTable.isRevoked eq false)
                },
            ) {
                it[isRevoked] = true
            }

        if (updated == 0) {
            return TokenValidationResult.AlreadyRevoked(familyId = tokenRow.familyId)
        }

        return TokenValidationResult.Valid(
            familyId = tokenRow.familyId,
            familyExpiresAt = tokenRow.familyExpiresAt,
        )
    }

    override suspend fun activeTokenFamilyExpiresAt(
        userId: Long,
        familyId: String,
        databaseNow: Instant,
    ): Instant? =
        RefreshTokensTable
            .select(RefreshTokensTable.familyExpiresAt)
            .where {
                (RefreshTokensTable.userId eq userId) and
                    (RefreshTokensTable.familyId eq familyId) and
                    (RefreshTokensTable.isRevoked eq booleanLiteral(false)) and
                    (RefreshTokensTable.expiresAt greater databaseNow) and
                    (RefreshTokensTable.familyExpiresAt greater databaseNow)
            }.limit(1)
            .singleOrNull()
            ?.get(RefreshTokensTable.familyExpiresAt)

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
        EmailVerificationTokenEntity.new {
            this.user = UserEntity[userId]
            this.token = token
            this.expiresAt = expiresAt
            this.createdAt = PostgresDatabaseClock.now()
        }
    }

    override suspend fun findVerificationToken(token: String): VerificationTokenRecord? =
        EmailVerificationTokensTable
            .selectAll()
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
        PasswordResetTokenEntity.new {
            this.user = UserEntity[userId]
            this.token = token
            this.expiresAt = expiresAt
            this.createdAt = PostgresDatabaseClock.now()
        }
    }

    override suspend fun findPasswordResetToken(token: String): PasswordResetToken? =
        PasswordResetTokensTable
            .selectAll()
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

private fun findVerificationTokenInList(hashes: List<String>): VerificationTokenRecord? =
    EmailVerificationTokensTable
        .selectAll()
        .where { EmailVerificationTokensTable.token inList hashes }
        .firstOrNull()
        ?.toVerificationTokenRecord()

private fun findPasswordResetTokenInList(hashes: List<String>): PasswordResetToken? =
    PasswordResetTokensTable
        .selectAll()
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
