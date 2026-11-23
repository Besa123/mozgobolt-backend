/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.user.data.database.UsersTable
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

object SyncEventsTable : Table("sync_events") {
    val id = long("id").autoIncrement()
    val userId =
        long("user_id").references(
            UsersTable.id,
            onDelete = ReferenceOption.CASCADE,
            onUpdate = ReferenceOption.RESTRICT,
        )
    val entityType = varchar("entity_type", 30)
    val entityId = long("entity_id")
    val operation = varchar("operation", 10)
    val occurredAt = timestamptz("occurred_at")

    init {
        index(false, userId, id)
    }

    override val primaryKey = PrimaryKey(id)
}
