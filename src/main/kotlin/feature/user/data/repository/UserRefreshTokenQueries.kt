/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.repository

import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.feature.user.data.database.RefreshTokensTable
import com.mozgobolt.feature.user.domain.model.ActiveSessionSummary
import com.mozgobolt.feature.user.domain.model.TokenValidationResult
import com.mozgobolt.feature.user.domain.model.isDpopBindingMatch
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.booleanLiteral
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.min
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant

internal fun insertRefreshTokenDsl(record: NewRefreshTokenRecord): Long {
    require(record.tokenExpiresAt <= record.familyExpiresAt) {
        "Refresh-token expiry must not exceed its family expiry"
    }
    return RefreshTokensTable
        .insertAndGetId {
            it[RefreshTokensTable.userId] = record.userId
            it[RefreshTokensTable.token] = record.token
            it[RefreshTokensTable.familyId] = record.familyId
            it[RefreshTokensTable.createdAt] = PostgresDatabaseClock.now()
            it[RefreshTokensTable.expiresAt] = record.tokenExpiresAt
            it[RefreshTokensTable.familyExpiresAt] = record.familyExpiresAt
            it[RefreshTokensTable.dpopJkt] = record.dpopJkt
            it[RefreshTokensTable.userAgentSummary] = record.userAgentSummary
            it[RefreshTokensTable.lastUsedAt] = record.lastUsedAt
        }.value
}

internal fun markRefreshTokenRotatedDsl(
    tokenId: Long,
    rotatedToTokenId: Long,
    rotatedAt: Instant,
) {
    RefreshTokensTable.update(where = { RefreshTokensTable.id eq tokenId }) {
        it[RefreshTokensTable.rotatedAt] = rotatedAt
        it[RefreshTokensTable.rotatedToTokenId] = rotatedToTokenId
    }
}

internal fun isRefreshTokenActiveDsl(
    tokenId: Long,
    databaseNow: Instant,
): Boolean =
    !RefreshTokensTable
        .select(RefreshTokensTable.id)
        .where {
            (RefreshTokensTable.id eq tokenId) and
                (RefreshTokensTable.isRevoked eq booleanLiteral(false)) and
                (RefreshTokensTable.expiresAt greater databaseNow) and
                (RefreshTokensTable.familyExpiresAt greater databaseNow)
        }.limit(1)
        .empty()

internal fun activeTokenFamilyExpiresAtDsl(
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

internal fun revokeSessionFamilyForUserDsl(
    userId: Long,
    familyId: String,
): Boolean {
    val now = PostgresDatabaseClock.now()
    return RefreshTokensTable.update(
        where = {
            (RefreshTokensTable.userId eq userId) and
                (RefreshTokensTable.familyId eq familyId) and
                (RefreshTokensTable.isRevoked eq booleanLiteral(false)) and
                (RefreshTokensTable.expiresAt greater now) and
                (RefreshTokensTable.familyExpiresAt greater now)
        },
    ) {
        it[RefreshTokensTable.isRevoked] = true
    } > 0
}

internal fun findRefreshTokenFamilyIdDsl(
    userId: Long,
    candidateTokenHashes: List<String>,
): String? {
    val distinctHashes = candidateTokenHashes.distinct()
    if (distinctHashes.isEmpty()) return null
    val tokenCondition =
        if (distinctHashes.size == 1) {
            RefreshTokensTable.token eq distinctHashes.single()
        } else {
            RefreshTokensTable.token inList distinctHashes
        }
    return RefreshTokensTable
        .select(RefreshTokensTable.familyId)
        .where { (RefreshTokensTable.userId eq userId) and tokenCondition }
        .limit(1)
        .singleOrNull()
        ?.get(RefreshTokensTable.familyId)
}

internal fun validateAndRevokeRefreshTokenDsl(
    userId: Long,
    candidateTokenHashes: List<String>,
    callerDpopJkt: String?,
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
        RefreshTokensTable
            .select(
                RefreshTokensTable.id,
                RefreshTokensTable.familyId,
                RefreshTokensTable.expiresAt,
                RefreshTokensTable.familyExpiresAt,
                RefreshTokensTable.isRevoked,
                RefreshTokensTable.rotatedAt,
                RefreshTokensTable.rotatedToTokenId,
                RefreshTokensTable.dpopJkt,
            ).where { (RefreshTokensTable.userId eq userId) and tokenCondition }
            .limit(1)
            .singleOrNull()
            ?: return TokenValidationResult.NotFound

    return claimOrReportRevokedRefreshToken(tokenRow, now, callerDpopJkt)
}

private fun claimOrReportRevokedRefreshToken(
    tokenRow: ResultRow,
    now: Instant,
    callerDpopJkt: String?,
): TokenValidationResult {
    val tokenId = tokenRow[RefreshTokensTable.id].value
    val familyExpiresAt = tokenRow[RefreshTokensTable.familyExpiresAt]
    val familyId = tokenRow[RefreshTokensTable.familyId]
    val storedDpopJkt = tokenRow[RefreshTokensTable.dpopJkt]
    val isUnexpired = tokenRow[RefreshTokensTable.expiresAt].isAfter(now) && familyExpiresAt.isAfter(now)
    if (!isUnexpired) return TokenValidationResult.NotFound

    val alreadyRevoked =
        TokenValidationResult.AlreadyRevoked(
            familyId = familyId,
            rotatedAt = tokenRow[RefreshTokensTable.rotatedAt],
            rotatedToTokenId = tokenRow[RefreshTokensTable.rotatedToTokenId],
            dpopJkt = storedDpopJkt,
        )
    return when {
        tokenRow[RefreshTokensTable.isRevoked] -> {
            alreadyRevoked
        }

        !isDpopBindingMatch(storedDpopJkt, callerDpopJkt) -> {
            TokenValidationResult.DpopMismatch
        }

        else -> {
            val updated =
                RefreshTokensTable.update(
                    where = { (RefreshTokensTable.id eq tokenId) and (RefreshTokensTable.isRevoked eq false) },
                ) {
                    it[RefreshTokensTable.isRevoked] = true
                }
            if (updated == 0) {
                alreadyRevoked
            } else {
                TokenValidationResult.Valid(
                    familyId = familyId,
                    familyExpiresAt = familyExpiresAt,
                    tokenId = tokenId,
                    dpopJkt = storedDpopJkt,
                )
            }
        }
    }
}

internal fun listActiveSessionsDsl(
    userId: Long,
    databaseNow: Instant,
    limit: Int,
): List<ActiveSessionSummary> {
    require(limit > 0) { "Active sessions limit must be positive, got $limit" }
    val activeRows =
        RefreshTokensTable
            .select(
                RefreshTokensTable.familyId,
                RefreshTokensTable.createdAt,
                RefreshTokensTable.lastUsedAt,
                RefreshTokensTable.expiresAt,
                RefreshTokensTable.userAgentSummary,
                RefreshTokensTable.dpopJkt,
            ).where {
                (RefreshTokensTable.userId eq userId) and
                    (RefreshTokensTable.isRevoked eq booleanLiteral(false)) and
                    (RefreshTokensTable.expiresAt greater databaseNow) and
                    (RefreshTokensTable.familyExpiresAt greater databaseNow)
            }.orderBy(
                RefreshTokensTable.lastUsedAt to SortOrder.DESC,
                RefreshTokensTable.familyId to SortOrder.ASC,
            ).limit(limit)
            .toList()
    if (activeRows.isEmpty()) return emptyList()

    val latestRowByFamily =
        activeRows
            .distinctBy { row -> row[RefreshTokensTable.familyId] }
            .associateBy { row -> row[RefreshTokensTable.familyId] }

    val minCreatedAtExpr = RefreshTokensTable.createdAt.min()
    val earliestCreatedByFamily =
        RefreshTokensTable
            .select(RefreshTokensTable.familyId, minCreatedAtExpr)
            .where {
                (RefreshTokensTable.userId eq userId) and
                    (RefreshTokensTable.familyId inList latestRowByFamily.keys)
            }.groupBy(RefreshTokensTable.familyId)
            .associate { row ->
                row[RefreshTokensTable.familyId] to row[minCreatedAtExpr]
            }

    return latestRowByFamily.map { (familyId, latestRow) ->
        ActiveSessionSummary(
            familyId = familyId,
            createdAt = earliestCreatedByFamily[familyId] ?: latestRow[RefreshTokensTable.createdAt],
            lastUsedAt = latestRow[RefreshTokensTable.lastUsedAt],
            expiresAt = latestRow[RefreshTokensTable.expiresAt],
            userAgentSummary = latestRow[RefreshTokensTable.userAgentSummary],
            isDpopBound = latestRow[RefreshTokensTable.dpopJkt] != null,
        )
    }
}
