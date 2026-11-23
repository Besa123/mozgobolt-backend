/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.database

import com.mozgobolt.core.database.timestamptz
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.greaterEq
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

    init {
        check("refresh_tokens_family_expires_at_check") {
            familyExpiresAt greaterEq expiresAt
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

    companion object : LongEntityClass<RefreshTokenEntity>(RefreshTokensTable)
}
