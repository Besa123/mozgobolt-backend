/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.sync.data.database.SyncEventsTable
import com.mozgobolt.feature.sync.data.database.SyncHintOutboxTable
import com.mozgobolt.feature.sync.data.repository.SyncHintOutboxRepositoryI
import com.mozgobolt.feature.sync.data.repository.SyncRepositoryI
import com.mozgobolt.feature.sync.domain.SyncHintOutboxRepository
import com.mozgobolt.feature.sync.domain.SyncHintTransport
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncEvent
import com.mozgobolt.feature.sync.domain.model.SyncHint
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget
import com.mozgobolt.feature.sync.domain.model.SyncHintOutboxDelivery
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val OUTBOX_TEST_START_TIME = Instant.parse("2030-01-02T03:04:05Z")

class SyncHintOutboxRealDatabaseTest {
    private data class PublishedHint(
        val userId: Long,
        val eventId: Long,
    )

    private class RecordingTransport(
        override val target: SyncHintDeliveryTarget,
    ) : SyncHintTransport {
        val published = ConcurrentLinkedQueue<PublishedHint>()

        override suspend fun publish(
            userId: Long,
            hint: SyncHint,
        ) {
            published += PublishedHint(userId, hint.eventId)
        }
    }

    private class MutableClock(
        var currentInstant: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = currentInstant
    }

    private class ClockedSyncHintOutboxRepository(
        private val delegate: SyncHintOutboxRepository,
        private val clock: Clock,
    ) : SyncHintOutboxRepository by delegate {
        override suspend fun currentDatabaseTime(): Instant = clock.instant()
    }

    private class RetryOnceTransport : SyncHintTransport {
        override val target: SyncHintDeliveryTarget = SyncHintDeliveryTarget.PUBNUB
        val attempts = AtomicInteger()
        val published = ConcurrentLinkedQueue<PublishedHint>()

        override suspend fun publish(
            userId: Long,
            hint: SyncHint,
        ) {
            if (attempts.incrementAndGet() == 1) throw IOException("temporary provider outage")
            published += PublishedHint(userId, hint.eventId)
        }
    }

    private class AcceptThenExpireLeaseTransport(
        private val clock: MutableClock,
    ) : SyncHintTransport {
        override val target: SyncHintDeliveryTarget = SyncHintDeliveryTarget.PUBNUB
        val published = ConcurrentLinkedQueue<PublishedHint>()
        private var expireNextLease = true

        override suspend fun publish(
            userId: Long,
            hint: SyncHint,
        ) {
            published += PublishedHint(userId, hint.eventId)
            if (expireNextLease) {
                expireNextLease = false
                clock.currentInstant = clock.currentInstant.plusSeconds(6)
            }
        }
    }

    private class AlwaysFailTransport : SyncHintTransport {
        override val target: SyncHintDeliveryTarget = SyncHintDeliveryTarget.PUBNUB
        val attempts = AtomicInteger()

        override suspend fun publish(
            userId: Long,
            hint: SyncHint,
        ) {
            attempts.incrementAndGet()
            throw IOException("provider remains unavailable")
        }
    }

    private class ClaimBarrierSyncHintOutboxRepository(
        private val delegate: SyncHintOutboxRepository,
        private val barrier: CyclicBarrier,
    ) : SyncHintOutboxRepository by delegate {
        override suspend fun claimBatch(
            now: Instant,
            leaseUntil: Instant,
            targets: Set<SyncHintDeliveryTarget>,
            limit: Int,
        ): List<SyncHintOutboxDelivery> {
            barrier.await(10, TimeUnit.SECONDS)
            return delegate.claimBatch(now, leaseUntil, targets, limit)
        }
    }

    @Test
    fun `enqueue without deliveries is a no-op`() =
        runBlocking {
            SyncHintOutboxRepositoryI().enqueue(events = emptyList(), targets = emptySet())
        }

    @Test
    fun `claiming configured targets leaves other transports pending`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val outbox = SyncHintOutboxRepositoryI()
            val syncRepository = SyncRepositoryI()
            tx.transactional {
                val event =
                    syncRepository.record(
                        userId = 1,
                        entityType = SyncEntityType.COMPANY,
                        entityId = 42,
                        operation = SyncOperation.UPSERT,
                        originDeviceId = null,
                    )
                outbox.enqueue(
                    listOf(event),
                    setOf(SyncHintDeliveryTarget.FCM, SyncHintDeliveryTarget.PUBNUB),
                )
            }

            val fcmDeliveries =
                tx.transactional {
                    val now = outbox.currentDatabaseTime()
                    outbox.claimBatch(
                        now = now,
                        leaseUntil = now.plusSeconds(60),
                        targets = setOf(SyncHintDeliveryTarget.FCM),
                        limit = 10,
                    )
                }
            val pubNubDeliveries =
                tx.transactional {
                    val now = outbox.currentDatabaseTime()
                    outbox.claimBatch(
                        now = now,
                        leaseUntil = now.plusSeconds(60),
                        targets = setOf(SyncHintDeliveryTarget.PUBNUB),
                        limit = 10,
                    )
                }

            assertEquals(listOf(SyncHintDeliveryTarget.FCM), fcmDeliveries.map { it.target })
            assertEquals(listOf(SyncHintDeliveryTarget.PUBNUB), pubNubDeliveries.map { it.target })
            assertEquals(fcmDeliveries.single().eventId, pubNubDeliveries.single().eventId)
        }
    }

    @Test
    fun `sync and outbox timestamps use PostgreSQL time`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val syncRepository = SyncRepositoryI()
            val outbox = SyncHintOutboxRepositoryI()

            tx.transactional {
                val earliestDatabaseTime = outbox.currentDatabaseTime()
                val event =
                    syncRepository.record(
                        userId = 1,
                        entityType = SyncEntityType.COMPANY,
                        entityId = 42,
                        operation = SyncOperation.UPSERT,
                        originDeviceId = null,
                    )
                outbox.enqueue(listOf(event), setOf(SyncHintDeliveryTarget.FCM))

                val persistedEventAt =
                    SyncEventsTable
                        .selectAll()
                        .where { SyncEventsTable.id eq event.id }
                        .single()[SyncEventsTable.occurredAt]
                val outboxRow =
                    SyncHintOutboxTable
                        .selectAll()
                        .where { SyncHintOutboxTable.eventId eq event.id }
                        .single()
                val latestDatabaseTime = outbox.currentDatabaseTime()

                assertEquals(event.occurredAt, persistedEventAt)
                assertTrue(event.occurredAt in earliestDatabaseTime..latestDatabaseTime)
                assertEquals(
                    outboxRow[SyncHintOutboxTable.createdAt],
                    outboxRow[SyncHintOutboxTable.nextAttemptAt],
                )
                assertTrue(outboxRow[SyncHintOutboxTable.createdAt] in earliestDatabaseTime..latestDatabaseTime)
            }
        }
    }

    @Test
    fun `sync rows and external deliveries commit or roll back together`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val outbox = SyncHintOutboxRepositoryI()
            val sync =
                SyncServiceI(
                    syncRepository = SyncRepositoryI(),
                    tx = tx,
                    syncHintOutboxRepository = outbox,
                    syncHintDeliveryTargets = setOf(SyncHintDeliveryTarget.FCM, SyncHintDeliveryTarget.PUBNUB),
                )

            tx.transactional {
                sync.recordChanges(
                    buildList {
                        listOf(42L, 43L).forEach { companyId ->
                            addAll(
                                SyncChange.forUsers(
                                    userIds = listOf(1L, 2L),
                                    entityType = SyncEntityType.COMPANY,
                                    entityId = companyId,
                                    operation = SyncOperation.UPSERT,
                                ),
                            )
                        }
                    },
                )
            }

            val user1Events = sync.changesSince(userId = 1, cursor = 0, limit = null).events
            val user2Events = sync.changesSince(userId = 2, cursor = 0, limit = null).events
            assertEquals(2, user1Events.size)
            assertEquals(2, user2Events.size)
            val committedOutboxRows =
                tx.transactional {
                    val now = outbox.currentDatabaseTime()
                    outbox.claimBatch(
                        now = now,
                        leaseUntil = now.plusSeconds(60),
                        targets = setOf(SyncHintDeliveryTarget.FCM, SyncHintDeliveryTarget.PUBNUB),
                        limit = 10,
                    )
                }
            assertEquals(4, committedOutboxRows.size)
            assertEquals(setOf(1L, 2L), committedOutboxRows.map { it.userId }.toSet())
            assertEquals(
                setOf(1L to user1Events.last().id, 2L to user2Events.last().id),
                committedOutboxRows.map { it.userId to it.eventId }.toSet(),
            )
            assertEquals(
                setOf(SyncHintDeliveryTarget.FCM, SyncHintDeliveryTarget.PUBNUB),
                committedOutboxRows.map { it.target }.toSet(),
            )
            assertEquals(
                mapOf(
                    user1Events.last().id to 2,
                    user2Events.last().id to 2,
                ),
                committedOutboxRows.groupingBy { it.eventId }.eachCount(),
            )
            tx.transactional {
                committedOutboxRows.forEach { delivery ->
                    outbox.markAttempted(
                        delivery.id,
                        delivery.leaseToken,
                        outbox.currentDatabaseTime(),
                    )
                }
            }

            assertFailsWith<IllegalStateException> {
                tx.transactional {
                    sync.recordChange(
                        userId = 1,
                        entityType = SyncEntityType.USER_PROFILE,
                        entityId = 1,
                        operation = SyncOperation.UPSERT,
                    )
                    error("force rollback after the sync event and outbox insert")
                }
            }

            assertEquals(2, sync.changesSince(userId = 1, cursor = 0, limit = null).events.size)
            val afterRollback =
                tx.transactional {
                    val now = outbox.currentDatabaseTime()
                    outbox.claimBatch(
                        now = now,
                        leaseUntil = now.plusSeconds(60),
                        targets = setOf(SyncHintDeliveryTarget.FCM, SyncHintDeliveryTarget.PUBNUB),
                        limit = 10,
                    )
                }
            assertEquals(
                emptySet(),
                afterRollback.map { it.id }.toSet(),
                "rolled-back mutations must not leave a sync event or external delivery job",
            )
        }
    }

    @Test
    fun `enqueue and claim batches span SQL parameter chunks`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val syncRepository = SyncRepositoryI()
            val outbox = SyncHintOutboxRepositoryI()
            val (eventIds, claimed) =
                tx.transactional {
                    val events = mutableListOf<SyncEvent>()
                    for (entityId in 1L..501L) {
                        events +=
                            syncRepository.record(
                                userId = 1L,
                                entityType = SyncEntityType.COMPANY,
                                entityId = entityId,
                                operation = SyncOperation.UPSERT,
                                originDeviceId = null,
                            )
                    }
                    outbox.enqueue(events, setOf(SyncHintDeliveryTarget.FCM))
                    val now = outbox.currentDatabaseTime()
                    events.map(SyncEvent::id) to
                        outbox.claimBatch(
                            now = now,
                            leaseUntil = now.plusSeconds(60),
                            targets = setOf(SyncHintDeliveryTarget.FCM),
                            limit = events.size,
                        )
                }

            assertEquals(501, claimed.size)
            assertEquals(eventIds.toSet(), claimed.map(SyncHintOutboxDelivery::eventId).toSet())
            assertTrue(claimed.all { it.attemptCount == 1 })
        }
    }

    @Test
    fun `a worker skips rows locked by another outbox claimant`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val syncRepository = SyncRepositoryI()
            val outbox = SyncHintOutboxRepositoryI()
            tx.transactional {
                val events =
                    listOf(
                        syncRepository.record(1, SyncEntityType.COMPANY, 1, SyncOperation.UPSERT),
                        syncRepository.record(1, SyncEntityType.COMPANY, 2, SyncOperation.UPSERT),
                    )
                outbox.enqueue(events, setOf(SyncHintDeliveryTarget.FCM))
            }

            val firstClaim = CompletableDeferred<SyncHintOutboxDelivery>()
            val releaseFirstClaim = CompletableDeferred<Unit>()
            coroutineScope {
                val firstWorker =
                    async(Dispatchers.IO) {
                        tx.transactional {
                            val now = outbox.currentDatabaseTime()
                            val claimed =
                                outbox
                                    .claimBatch(
                                        now,
                                        now.plusSeconds(60),
                                        targets = setOf(SyncHintDeliveryTarget.FCM),
                                        limit = 1,
                                    ).single()
                            firstClaim.complete(claimed)
                            withTimeout(5.seconds) { releaseFirstClaim.await() }
                            claimed
                        }
                    }
                val lockedDelivery = withTimeout(5.seconds) { firstClaim.await() }

                try {
                    val secondDelivery =
                        withTimeout(5.seconds) {
                            tx.transactional {
                                val now = outbox.currentDatabaseTime()
                                outbox
                                    .claimBatch(
                                        now,
                                        now.plusSeconds(60),
                                        targets = setOf(SyncHintDeliveryTarget.FCM),
                                        limit = 1,
                                    ).single()
                            }
                        }
                    assertNotEquals(lockedDelivery.id, secondDelivery.id)
                } finally {
                    releaseFirstClaim.complete(Unit)
                }

                firstWorker.await()
            }
        }
    }

    @Test
    fun `two Ktor-style workers deliver each batched hint once under concurrent claims`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val outbox: SyncHintOutboxRepository = SyncHintOutboxRepositoryI()
            val sync =
                SyncServiceI(
                    syncRepository = SyncRepositoryI(),
                    tx = tx,
                    syncHintOutboxRepository = outbox,
                    syncHintDeliveryTargets = setOf(SyncHintDeliveryTarget.FCM, SyncHintDeliveryTarget.PUBNUB),
                )
            val eventCount = 24
            val eventsPerBatch = 8
            val batchCount = eventCount / eventsPerBatch
            tx.transactional {
                repeat(batchCount) { batchIndex ->
                    val firstEntityId = (batchIndex * eventsPerBatch + 1).toLong()
                    sync.recordChanges(
                        (firstEntityId until firstEntityId + eventsPerBatch).map { companyId ->
                            SyncChange(
                                userId = 1L,
                                entityType = SyncEntityType.COMPANY,
                                entityId = companyId,
                                operation = SyncOperation.UPSERT,
                            )
                        },
                    )
                }
            }

            val fcm = RecordingTransport(SyncHintDeliveryTarget.FCM)
            val pubNub = RecordingTransport(SyncHintDeliveryTarget.PUBNUB)
            val scope = ApplicationBackgroundScope(Dispatchers.IO)
            val claimBarrier = CyclicBarrier(2)
            val workerA =
                SyncHintOutboxWorker(
                    ClaimBarrierSyncHintOutboxRepository(outbox, claimBarrier),
                    tx,
                    listOf(fcm, pubNub),
                    scope,
                    batchSize = 16,
                )
            val workerB =
                SyncHintOutboxWorker(
                    ClaimBarrierSyncHintOutboxRepository(outbox, claimBarrier),
                    tx,
                    listOf(fcm, pubNub),
                    scope,
                    batchSize = 16,
                )
            try {
                val claimed =
                    coroutineScope {
                        listOf(
                            async(Dispatchers.IO) { workerA.processAvailableOnce() },
                            async(Dispatchers.IO) { workerB.processAvailableOnce() },
                        ).awaitAll()
                    }
                assertEquals(batchCount * 2, claimed.sum())
            } finally {
                runBlocking { scope.cancelAndJoin() }
            }

            val events =
                sync
                    .changesSince(userId = 1, cursor = 0, limit = null)
                    .events
            assertEquals(eventCount, events.size)
            val expectedHintIds = events.chunked(eventsPerBatch).map { it.last().id }.toSet()
            assertEquals(batchCount, fcm.published.size)
            assertEquals(batchCount, pubNub.published.size)
            assertTrue(fcm.published.all { it.userId == 1L && it.eventId in expectedHintIds })
            assertTrue(pubNub.published.all { it.userId == 1L && it.eventId in expectedHintIds })
            val fcmEventIds =
                fcm.published
                    .map(PublishedHint::eventId)
                    .toSet()
            val pubNubEventIds =
                pubNub.published
                    .map(PublishedHint::eventId)
                    .toSet()
            assertEquals(
                batchCount,
                fcmEventIds.size,
            )
            assertEquals(
                batchCount,
                pubNubEventIds.size,
            )
            assertEquals(expectedHintIds, fcmEventIds)
            assertEquals(expectedHintIds, pubNubEventIds)
        }
    }

    @Test
    fun `transient PubNub failure is retried from the transactional outbox`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val outbox = SyncHintOutboxRepositoryI()
            val sync =
                SyncServiceI(
                    syncRepository = SyncRepositoryI(),
                    tx = tx,
                    syncHintOutboxRepository = outbox,
                    syncHintDeliveryTargets = setOf(SyncHintDeliveryTarget.PUBNUB),
                )
            sync.recordChange(
                userId = 1,
                entityType = SyncEntityType.COMPANY,
                entityId = 42,
                operation = SyncOperation.UPSERT,
            )
            val clock = MutableClock(OUTBOX_TEST_START_TIME)
            val transport = RetryOnceTransport()
            val worker =
                SyncHintOutboxWorker(
                    repository = ClockedSyncHintOutboxRepository(outbox, clock),
                    tx = tx,
                    transports = listOf(transport),
                    backgroundScope = ApplicationBackgroundScope(Dispatchers.IO),
                )

            assertEquals(1, worker.processAvailableOnce())
            assertEquals(1, transport.attempts.get())
            assertTrue(transport.published.isEmpty())

            clock.currentInstant = clock.currentInstant.plusSeconds(2)
            assertEquals(1, worker.processAvailableOnce())

            assertEquals(2, transport.attempts.get())
            assertEquals(1, transport.published.size)
            assertEquals(1L, transport.published.single().userId)
        }
    }

    @Test
    fun `provider acceptance followed by lease expiry can redeliver the same hint`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val outbox = SyncHintOutboxRepositoryI()
            val sync =
                SyncServiceI(
                    syncRepository = SyncRepositoryI(),
                    tx = tx,
                    syncHintOutboxRepository = outbox,
                    syncHintDeliveryTargets = setOf(SyncHintDeliveryTarget.PUBNUB),
                )
            sync.recordChange(
                userId = 1,
                entityType = SyncEntityType.COMPANY,
                entityId = 42,
                operation = SyncOperation.UPSERT,
            )
            val durableEvents = sync.changesSince(userId = 1, cursor = 0, limit = null).events
            val eventId = durableEvents.single().id
            val clock = MutableClock(OUTBOX_TEST_START_TIME)
            val transport = AcceptThenExpireLeaseTransport(clock)
            val scope = ApplicationBackgroundScope(Dispatchers.IO)
            val worker =
                SyncHintOutboxWorker(
                    repository = ClockedSyncHintOutboxRepository(outbox, clock),
                    tx = tx,
                    transports = listOf(transport),
                    backgroundScope = scope,
                    leaseDuration = 5.seconds,
                )

            try {
                assertEquals(1, worker.processAvailableOnce())
                assertEquals(1, transport.published.size)
                assertEquals(1, outboxRowCount(tx))

                assertEquals(1, worker.processAvailableOnce())

                assertEquals(listOf(eventId, eventId), transport.published.map(PublishedHint::eventId))
                assertEquals(0, outboxRowCount(tx))
            } finally {
                runBlocking { scope.cancelAndJoin() }
            }
        }
    }

    @Test
    fun `terminal provider failures stop retrying and are purged after retention`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val outbox = SyncHintOutboxRepositoryI()
            val sync =
                SyncServiceI(
                    syncRepository = SyncRepositoryI(),
                    tx = tx,
                    syncHintOutboxRepository = outbox,
                    syncHintDeliveryTargets = setOf(SyncHintDeliveryTarget.PUBNUB),
                )
            sync.recordChange(
                userId = 1,
                entityType = SyncEntityType.COMPANY,
                entityId = 42,
                operation = SyncOperation.UPSERT,
            )
            val clock = MutableClock(OUTBOX_TEST_START_TIME)
            val transport = AlwaysFailTransport()
            val scope = ApplicationBackgroundScope(Dispatchers.IO)
            val worker =
                SyncHintOutboxWorker(
                    repository = ClockedSyncHintOutboxRepository(outbox, clock),
                    tx = tx,
                    transports = listOf(transport),
                    backgroundScope = scope,
                )

            try {
                repeat(8) { attempt ->
                    assertEquals(1, worker.processAvailableOnce())
                    assertEquals(attempt + 1, transport.attempts.get())
                    clock.currentInstant = clock.currentInstant.plusSeconds(600)
                }

                assertEquals(0, worker.processAvailableOnce())
                assertEquals(8, transport.attempts.get())
                assertEquals(1, outboxRowCount(tx))

                clock.currentInstant = clock.currentInstant.plusSeconds(8 * 24 * 60 * 60)
                assertEquals(0, worker.processAvailableOnce())
                assertEquals(0, outboxRowCount(tx))
            } finally {
                runBlocking { scope.cancelAndJoin() }
            }
        }
    }

    private suspend fun outboxRowCount(tx: TransactionalRunner): Int =
        tx.transactional { SyncHintOutboxTable.selectAll().toList().size }
}
