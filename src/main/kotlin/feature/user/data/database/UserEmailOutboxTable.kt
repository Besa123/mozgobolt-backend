/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.user.domain.model.UserEmailType
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList

data object UserEmailOutboxTable : LongIdTable("user_email_outbox") {
    val userId =
        long("user_id")
            .references(
                UsersTable.id,
                onDelete = ReferenceOption.CASCADE,
                onUpdate = ReferenceOption.RESTRICT,
            ).index()
    val type = enumerationByName<UserEmailType>("email_type", 20)
    val tokenHash = varchar("token_hash", 64)
    val encryptedToken = text("encrypted_token")
    val expiresAt = timestamptz("expires_at")
    val createdAt = timestamptz("created_at")
    val correlationId = varchar("correlation_id", 36).nullable()
    val attemptCount = integer("attempt_count").default(0)
    val nextAttemptAt = timestamptz("next_attempt_at")
    val leaseUntil = timestamptz("lease_until").nullable()
    val leaseToken = varchar("lease_token", 36).nullable()
    val failedAt = timestamptz("failed_at").nullable()
    val lastFailureType = varchar("last_failure_type", 100).nullable()

    init {
        check("user_email_outbox_email_type_check") {
            type inList UserEmailType.entries
        }
        check("user_email_outbox_attempt_count_nonnegative_check") {
            attemptCount greaterEq 0
        }
        uniqueIndex(type, tokenHash)
        index(false, failedAt, nextAttemptAt, leaseUntil)
        index(false, expiresAt)
    }
}
