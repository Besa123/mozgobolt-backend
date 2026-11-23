/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.feature.sync.domain.SyncHintOutboxRepository
import com.mozgobolt.feature.sync.domain.SyncRepository
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncEvent
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.sync.domain.model.SyncPage

private const val DEFAULT_PAGE_SIZE = 200
private const val MAX_PAGE_SIZE = 500

class SyncServiceI(
    private val syncRepository: SyncRepository,
    private val tx: TransactionalRunner,
    private val syncHintOutboxRepository: SyncHintOutboxRepository? = null,
    private val syncHintDeliveryTargets: Set<SyncHintDeliveryTarget> = emptySet(),
) : SyncService {
    init {
        require(syncHintDeliveryTargets.isEmpty() || syncHintOutboxRepository != null) {
            "External sync hint targets require a transactional outbox repository"
        }
    }

    override suspend fun recordChange(
        userId: Long,
        entityType: SyncEntityType,
        entityId: Long,
        operation: SyncOperation,
        originDeviceId: String?,
    ) {
        recordChanges(listOf(SyncChange(userId, entityType, entityId, operation, originDeviceId)))
    }

    override suspend fun recordChanges(changes: List<SyncChange>) {
        if (changes.isEmpty()) return

        tx.transactional {
            val outbox =
                if (syncHintDeliveryTargets.isEmpty()) {
                    null
                } else {
                    checkNotNull(syncHintOutboxRepository)
                }
            val latestEventByUser = outbox?.let { mutableMapOf<Long, SyncEvent>() }

            changes
                .sortedBy(SyncChange::userId)
                .forEach { change ->
                    val event =
                        syncRepository.record(
                            userId = change.userId,
                            entityType = change.entityType,
                            entityId = change.entityId,
                            operation = change.operation,
                            originDeviceId = change.originDeviceId,
                        )
                    latestEventByUser?.let { latestEvents ->
                        val latestForUser = latestEvents[event.userId]
                        if (latestForUser == null || event.id > latestForUser.id) {
                            latestEvents[event.userId] = event
                        }
                    }
                }

            if (outbox != null) {
                outbox.enqueue(
                    events = checkNotNull(latestEventByUser).values.toList(),
                    targets = syncHintDeliveryTargets,
                )
            }
        }
    }

    override suspend fun changesSince(
        userId: Long,
        cursor: Long,
        limit: Int?,
    ): SyncPage {
        val clampedLimit = (limit ?: DEFAULT_PAGE_SIZE).coerceIn(1, MAX_PAGE_SIZE)

        return tx.transactional { syncRepository.findSince(userId, cursor, clampedLimit) }
    }
}
