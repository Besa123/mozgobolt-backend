/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media.database

import com.mozgobolt.core.database.timestamptz
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNull

data object MediaDeletionOutboxTable : LongIdTable("media_deletion_outbox") {
    val storageKey = text("storage_key")
    val attemptCount = integer("attempt_count").default(0)
    val nextAttemptAt = timestamptz("next_attempt_at")
    val leaseUntil = timestamptz("lease_until").nullable()
    val leaseToken = text("lease_token").nullable()
    val failedAt = timestamptz("failed_at").nullable()
    val lastFailureType = text("last_failure_type").nullable()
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
