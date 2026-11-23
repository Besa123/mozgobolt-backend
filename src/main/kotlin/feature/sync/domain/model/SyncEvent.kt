/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.domain.model

import java.time.Instant

/** A durable change event; raw names preserve fields introduced by a newer server during rolling upgrades. */
data class SyncEvent(
    val id: Long,
    val userId: Long,
    /** `null` when this event uses an entity type written by a newer deployment. */
    val entityType: SyncEntityType?,
    val entityId: Long,
    /** `null` when this event uses an operation written by a newer deployment. */
    val operation: SyncOperation?,
    val occurredAt: Instant,
    /** Original database value, retained so older servers can forward unknown future types. */
    val entityTypeName: String = entityType?.name.orEmpty(),
    /** Original database value, retained so older servers can forward unknown future operations. */
    val operationName: String = operation?.name.orEmpty(),
)
