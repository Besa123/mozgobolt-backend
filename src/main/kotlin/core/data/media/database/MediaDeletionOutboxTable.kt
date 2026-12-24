/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.core.domain.media.IMAGE_STORAGE_KEY_MAX_LENGTH
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNull

data object MediaDeletionOutboxTable : LongIdTable("media_deletion_outbox") {
    val storageKey = varchar("storage_key", IMAGE_STORAGE_KEY_MAX_LENGTH)
    val attemptCount = integer("attempt_count").default(0)
    val nextAttemptAt = timestamptz("next_attempt_at")
    val leaseUntil = timestamptz("lease_until").nullable()
    val leaseToken = varchar("lease_token", 36).nullable()
    val failedAt = timestamptz("failed_at").nullable()
    val lastFailureType = varchar("last_failure_type", 100).nullable()
    val createdAt = timestamptz("created_at")

    init {
        check("media_deletion_outbox_attempt_count_nonnegative_check") {
            attemptCount greaterEq 0
        }
        index(
            "media_deletion_outbox_due_id_idx",
            false,
            nextAttemptAt,
            id,
            filterCondition = { failedAt.isNull() },
        )
    }
}
