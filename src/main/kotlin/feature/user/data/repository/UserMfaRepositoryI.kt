/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.repository

import com.mozgobolt.feature.user.data.database.UserMfaRecoveryCodesTable
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.domain.UserMfaRepository
import com.mozgobolt.feature.user.domain.model.UserMfaRecord
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant

private const val MAX_RECOVERY_CODE_BATCH_SIZE = 1_000

private val MFA_COLUMNS =
    listOf(
        UsersTable.id,
        UsersTable.totpSecretEncrypted,
        UsersTable.totpPendingSecretEncrypted,
        UsersTable.totpEnabledAt,
        UsersTable.lastUsedTotpStep,
    )

class UserMfaRepositoryI : UserMfaRepository {
    override suspend fun findMfaRecord(userId: Long): UserMfaRecord? =
        UsersTable
            .select(MFA_COLUMNS)
            .where { UsersTable.id eq userId }
            .singleOrNull()
            ?.toUserMfaRecord()

    override suspend fun stagePendingTotpSecret(
        userId: Long,
        encryptedSecret: String,
    ) {
        require(encryptedSecret.isNotBlank()) { "Encrypted pending TOTP secret must not be blank" }
        UsersTable.update(where = { UsersTable.id eq userId }) {
            it[totpPendingSecretEncrypted] = encryptedSecret
        }
    }

    override suspend fun activateTotp(
        userId: Long,
        encryptedSecret: String,
        enabledAt: Instant,
        initialStep: Long,
    ) {
        require(encryptedSecret.isNotBlank()) { "Encrypted TOTP secret must not be blank" }
        require(initialStep >= 0L) { "Initial TOTP step must be non-negative" }
        UsersTable.update(where = { UsersTable.id eq userId }) {
            it[totpSecretEncrypted] = encryptedSecret
            it[totpPendingSecretEncrypted] = null
            it[totpEnabledAt] = enabledAt
            it[lastUsedTotpStep] = initialStep
        }
    }

    override suspend fun disableTotp(userId: Long) {
        UsersTable.update(where = { UsersTable.id eq userId }) {
            it[totpSecretEncrypted] = null
            it[totpPendingSecretEncrypted] = null
            it[totpEnabledAt] = null
            it[lastUsedTotpStep] = null
        }
        UserMfaRecoveryCodesTable.deleteWhere { UserMfaRecoveryCodesTable.userId eq userId }
    }

    override suspend fun updateLastUsedTotpStep(
        userId: Long,
        step: Long,
    ) {
        require(step >= 0L) { "TOTP step must be non-negative" }
        val updated =
            UsersTable.update(
                where = {
                    (UsersTable.id eq userId) and
                        (UsersTable.lastUsedTotpStep.isNull() or (UsersTable.lastUsedTotpStep less step))
                },
            ) {
                it[lastUsedTotpStep] = step
            }
        check(updated == 1) { "Non-monotonic TOTP step rejected for userId=$userId" }
    }

    override suspend fun replaceRecoveryCodes(
        userId: Long,
        codeHashes: List<String>,
        createdAt: Instant,
    ) {
        UserMfaRecoveryCodesTable.deleteWhere { UserMfaRecoveryCodesTable.userId eq userId }
        val distinctHashes = codeHashes.distinct()
        if (distinctHashes.isEmpty()) return

        distinctHashes.chunked(MAX_RECOVERY_CODE_BATCH_SIZE).forEach { batch ->
            UserMfaRecoveryCodesTable.batchInsert(
                data = batch,
                shouldReturnGeneratedValues = false,
                useMultiRowValues = true,
            ) { codeHash ->
                this[UserMfaRecoveryCodesTable.userId] = userId
                this[UserMfaRecoveryCodesTable.codeHash] = codeHash
                this[UserMfaRecoveryCodesTable.usedAt] = null
                this[UserMfaRecoveryCodesTable.createdAt] = createdAt
            }
        }
    }

    override suspend fun consumeRecoveryCode(
        userId: Long,
        candidateHashes: List<String>,
        usedAt: Instant,
    ): Boolean {
        val distinctHashes = candidateHashes.distinct()
        if (distinctHashes.isEmpty()) return false

        val updated =
            UserMfaRecoveryCodesTable.update(
                where = {
                    (UserMfaRecoveryCodesTable.userId eq userId) and
                        (UserMfaRecoveryCodesTable.codeHash inList distinctHashes) and
                        UserMfaRecoveryCodesTable.usedAt.isNull()
                },
            ) {
                it[UserMfaRecoveryCodesTable.usedAt] = usedAt
            }
        return updated == 1
    }
}

private fun ResultRow.toUserMfaRecord(): UserMfaRecord =
    UserMfaRecord(
        userId = this[UsersTable.id].value,
        totpSecretEncrypted = this[UsersTable.totpSecretEncrypted],
        totpPendingSecretEncrypted = this[UsersTable.totpPendingSecretEncrypted],
        totpEnabledAt = this[UsersTable.totpEnabledAt],
        lastUsedTotpStep = this[UsersTable.lastUsedTotpStep],
    )
