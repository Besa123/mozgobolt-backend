/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.database

import com.mozgobolt.core.database.timestamptz
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.dao.LongEntity
import org.jetbrains.exposed.v1.dao.LongEntityClass

object RefreshTokensTable : LongIdTable("refresh_tokens") {
    val userId =
        reference(
            name = "user_id",
            refColumn = UsersTable.id,
            onDelete = ReferenceOption.CASCADE,
            onUpdate = ReferenceOption.RESTRICT,
        ).index()
    val token = varchar("token", 64).uniqueIndex()
    val familyId = varchar("family_id", 36).index()
    val isRevoked = bool("is_revoked").default(false)
    val createdAt = timestamptz("created_at")
    val expiresAt = timestamptz("expires_at")
    val familyExpiresAt = timestamptz("family_expires_at").index()
    val rotatedAt = timestamptz("rotated_at").nullable()
    val rotatedToTokenId =
        long("rotated_to_token_id")
            .references(
                id,
                onDelete = ReferenceOption.SET_NULL,
                onUpdate = ReferenceOption.RESTRICT,
            ).nullable()
    val dpopJkt = varchar("dpop_jkt", 64).nullable()
    val userAgentSummary = varchar("user_agent_summary", 120).nullable()
    val lastUsedAt = timestamptz("last_used_at").databaseGenerated()

    init {
        check("refresh_tokens_family_expires_at_check") {
            familyExpiresAt greaterEq expiresAt
        }
        check("refresh_tokens_rotated_to_check") {
            rotatedToTokenId.isNull() or rotatedAt.isNotNull()
        }
    }
}

class RefreshTokenEntity(
    id: EntityID<Long>,
) : LongEntity(id) {
    var user by UserEntity referencedOn RefreshTokensTable.userId
    var token by RefreshTokensTable.token
    var familyId by RefreshTokensTable.familyId
    var isRevoked by RefreshTokensTable.isRevoked
    var createdAt by RefreshTokensTable.createdAt
    var expiresAt by RefreshTokensTable.expiresAt
    var familyExpiresAt by RefreshTokensTable.familyExpiresAt
    var rotatedAt by RefreshTokensTable.rotatedAt
    var rotatedToTokenId by RefreshTokensTable.rotatedToTokenId
    var dpopJkt by RefreshTokensTable.dpopJkt
    var userAgentSummary by RefreshTokensTable.userAgentSummary
    var lastUsedAt by RefreshTokensTable.lastUsedAt

    companion object : LongEntityClass<RefreshTokenEntity>(RefreshTokensTable)
}
