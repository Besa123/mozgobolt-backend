/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.data.database

import com.mozgobolt.core.database.timestamptz
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.isNull

object UserMfaRecoveryCodesTable : LongIdTable("user_mfa_recovery_codes") {
    val userId =
        reference(
            name = "user_id",
            refColumn = UsersTable.id,
            onDelete = ReferenceOption.CASCADE,
            onUpdate = ReferenceOption.RESTRICT,
        )
    val codeHash = varchar("code_hash", 64)
    val usedAt = timestamptz("used_at").nullable()
    val createdAt = timestamptz("created_at")

    init {
        uniqueIndex("user_mfa_recovery_codes_user_id_code_hash_unique", userId, codeHash)
        index(
            "user_mfa_recovery_codes_unused_user_idx",
            false,
            userId,
            filterCondition = { usedAt.isNull() },
        )
    }
}
