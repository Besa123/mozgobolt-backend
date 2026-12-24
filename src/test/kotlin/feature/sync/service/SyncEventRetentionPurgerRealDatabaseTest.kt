/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.service

import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.sync.data.database.SyncEventsTable
import com.mozgobolt.feature.sync.data.repository.SyncRepositoryI
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.selectAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.toJavaDuration

class SyncEventRetentionPurgerRealDatabaseTest {
    @Test
    fun `invalid purger parameters are rejected`() {
        val scope = ApplicationBackgroundScope()
        try {
            assertFailsWith<IllegalArgumentException> {
                SyncEventRetentionPurger(
                    repository = SyncRepositoryI(),
                    tx = NoopTransactionalRunner(),
                    backgroundScope = scope,
                    retentionPeriod = Duration.ZERO,
                )
            }
            assertFailsWith<IllegalArgumentException> {
                SyncEventRetentionPurger(
                    repository = SyncRepositoryI(),
                    tx = NoopTransactionalRunner(),
                    backgroundScope = scope,
                    batchSize = 0,
                )
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `chunked purge deletes over 1000 expired sync_events while keeping recent events`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = SyncRepositoryI()
            val now = tx.transactional { repository.currentDatabaseTime() }
            val expiredAt = now.minus((DEFAULT_SYNC_EVENT_RETENTION_DAYS + 1).days.toJavaDuration())
            val retainedAt = now.minus((DEFAULT_SYNC_EVENT_RETENTION_DAYS - 1).days.toJavaDuration())

            tx.transactional {
                val rows =
                    (1..1_150).map { idx -> idx to expiredAt } +
                        (1_151..1_155).map { idx -> idx to retainedAt }
                SyncEventsTable.batchInsert(
                    data = rows,
                    shouldReturnGeneratedValues = false,
                    useMultiRowValues = true,
                ) { (idx, timestamp) ->
                    this[SyncEventsTable.userId] = 1L
                    this[SyncEventsTable.entityType] = SyncEntityType.COMPANY.name
                    this[SyncEventsTable.entityId] = idx.toLong()
                    this[SyncEventsTable.operation] = SyncOperation.UPSERT.name
                    this[SyncEventsTable.occurredAt] = timestamp
                }
            }

            val scope = ApplicationBackgroundScope()
            val purger =
                SyncEventRetentionPurger(
                    repository = repository,
                    tx = tx,
                    backgroundScope = scope,
                    batchSize = 500,
                )
            try {
                assertEquals(1_150, purger.purge())
                val remainingTimestamps =
                    tx.transactional {
                        SyncEventsTable.selectAll().map { it[SyncEventsTable.occurredAt] }
                    }
                assertEquals(5, remainingTimestamps.size)
            } finally {
                scope.cancel()
            }
        }
    }
}
