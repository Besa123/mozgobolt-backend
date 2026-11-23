/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.database

import com.mozgobolt.core.database.timestamptz
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.dao.LongEntity
import org.jetbrains.exposed.v1.dao.LongEntityClass

object PasswordResetTokensTable : LongIdTable("password_reset_tokens") {
    val userId =
        reference(
            name = "user_id",
            refColumn = UsersTable.id,
            onDelete = ReferenceOption.CASCADE,
            onUpdate = ReferenceOption.RESTRICT,
        ).index()
    val token = varchar("token", 64).uniqueIndex()
    val expiresAt = timestamptz("expires_at").index()
    val used = bool("used").default(false)
    val usedAt = timestamptz("used_at").nullable()
    val createdAt = timestamptz("created_at")

    init {
        check("password_reset_tokens_used_at_check") {
            (used eq true) or usedAt.isNull()
        }
    }
}

class PasswordResetTokenEntity(
    id: EntityID<Long>,
) : LongEntity(id) {
    var user by UserEntity referencedOn PasswordResetTokensTable.userId
    var token by PasswordResetTokensTable.token
    var expiresAt by PasswordResetTokensTable.expiresAt
    var used by PasswordResetTokensTable.used
    var usedAt by PasswordResetTokensTable.usedAt
    var createdAt by PasswordResetTokensTable.createdAt

    companion object : LongEntityClass<PasswordResetTokenEntity>(PasswordResetTokensTable)
}
