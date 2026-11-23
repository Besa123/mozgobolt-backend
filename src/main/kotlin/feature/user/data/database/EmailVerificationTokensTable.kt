/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.database

import com.mozgobolt.core.database.timestamptz
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.dao.LongEntity
import org.jetbrains.exposed.v1.dao.LongEntityClass

object EmailVerificationTokensTable : LongIdTable("email_verification_tokens") {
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
    val createdAt = timestamptz("created_at")
}

class EmailVerificationTokenEntity(
    id: EntityID<Long>,
) : LongEntity(id) {
    var user by UserEntity referencedOn EmailVerificationTokensTable.userId
    var token by EmailVerificationTokensTable.token
    var expiresAt by EmailVerificationTokensTable.expiresAt
    var used by EmailVerificationTokensTable.used
    var createdAt by EmailVerificationTokensTable.createdAt

    companion object : LongEntityClass<EmailVerificationTokenEntity>(EmailVerificationTokensTable)
}
