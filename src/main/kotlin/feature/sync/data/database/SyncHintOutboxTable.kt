/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget
import com.mozgobolt.feature.user.data.database.UsersTable
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull

data object SyncHintOutboxTable : LongIdTable("sync_hint_outbox") {
    val userId =
        long("user_id")
            .references(
                UsersTable.id,
                onDelete = ReferenceOption.CASCADE,
                onUpdate = ReferenceOption.RESTRICT,
            )
    val eventId =
        long("event_id")
            .references(
                SyncEventsTable.id,
                onDelete = ReferenceOption.CASCADE,
                onUpdate = ReferenceOption.RESTRICT,
            )
    val target = enumerationByName<SyncHintDeliveryTarget>("target", 10)
    val createdAt = timestamptz("created_at")
    val correlationId = varchar("correlation_id", 36).nullable()
    val attemptCount = integer("attempt_count").default(0)
    val nextAttemptAt = timestamptz("next_attempt_at")
    val leaseUntil = timestamptz("lease_until").nullable()
    val leaseToken = varchar("lease_token", 36).nullable()
    val failedAt = timestamptz("failed_at").nullable()
    val lastFailureType = varchar("last_failure_type", 100).nullable()

    init {
        check("sync_hint_outbox_target_check") {
            target inList listOf(SyncHintDeliveryTarget.FCM, SyncHintDeliveryTarget.PUBNUB)
        }
        check("sync_hint_outbox_attempt_count_nonnegative_check") {
            attemptCount greaterEq 0
        }
        uniqueIndex(eventId, target)
        index(
            null,
            false,
            nextAttemptAt,
            id,
            filterCondition = { failedAt.isNull() },
        )
    }
}
