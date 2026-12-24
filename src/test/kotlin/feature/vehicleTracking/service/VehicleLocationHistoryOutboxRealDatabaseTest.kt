/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationHistoryOutboxTable
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationsTable
import com.mozgobolt.feature.vehicleTracking.data.repository.INVALID_IDEMPOTENCY_KEY_FAILURE
import com.mozgobolt.feature.vehicleTracking.data.repository.PostgresVehicleLocationPartitionManager
import com.mozgobolt.feature.vehicleTracking.domain.ClaimedOutboxBatch
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationRepository
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.withRealVehicleTrackingDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.SQLException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class VehicleLocationHistoryOutboxRealDatabaseTest {
    private class PauseAfterClaimRepository(
        private val delegate: VehicleLocationHistoryOutboxRepository,
        private val claimed: CompletableDeferred<Unit>,
        private val continueProcessing: CompletableDeferred<Unit>,
    ) : VehicleLocationHistoryOutboxRepository by delegate {
        override suspend fun claimBatch(
            now: Instant,
            limit: Int,
        ): ClaimedOutboxBatch {
            val claimed = delegate.claimBatch(now, limit)
            if (claimed.points.isNotEmpty()) {
                claimed.points.also {
                    this.claimed.complete(Unit)
                    continueProcessing.await()
                }
            }
            return claimed
        }
    }

    private class RejectOneSequenceRepository(
        private val delegate: VehicleLocationRepository,
        private val rejectedSequence: Long,
    ) : VehicleLocationRepository by delegate {
        override suspend fun insertAllForCurrentReferences(updates: List<VehicleLocationUpdate>): Int {
            if (updates.any { it.locationSequence == rejectedSequence }) {
                throw SQLException("simulated row constraint failure", "23514")
            }
            return delegate.insertAllForCurrentReferences(updates)
        }
    }

    @Test
    fun `large staged bursts are persisted in bounded batches with no points left in the outbox`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val startedAt = Instant.now().minusSeconds(10)
            val assignmentId = harness.seedActiveAssignment(vehicleId, startedAt)
            val updates = updates(vehicleId, assignmentId, startedAt, pointCount = 1_200)
            val outbox = harness.historyOutboxRepository
            val worker =
                VehicleLocationHistoryOutboxWorker(
                    outbox = outbox,
                    repository = harness.locationRepository,
                    tx = harness.tx,
                    backgroundScope = ApplicationBackgroundScope(),
                    batchSize = 400,
                )

            harness.tx.transactional { outbox.enqueue(updates) }

            assertEquals(400, worker.processBatchOnce())
            assertEquals(400, worker.processBatchOnce())
            assertEquals(400, worker.processBatchOnce())
            assertEquals(null, worker.processBatchOnce())
            assertEquals(1_200L, harness.countLocations())
            assertEquals(
                0L,
                harness.tx.transactional { VehicleLocationHistoryOutboxTable.selectAll().count() },
            )
        }
    }

    @Test
    fun `multiple app workers skip rows locked by another instance`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val startedAt = Instant.now().minusSeconds(10)
            val assignmentId = harness.seedActiveAssignment(vehicleId, startedAt)
            val updates = updates(vehicleId, assignmentId, startedAt, pointCount = 2)
            val outbox = harness.historyOutboxRepository
            harness.tx.transactional { outbox.enqueue(updates) }

            coroutineScope {
                val claimed = CompletableDeferred<Unit>()
                val continueFirstWorker = CompletableDeferred<Unit>()
                val firstWorker =
                    VehicleLocationHistoryOutboxWorker(
                        outbox =
                            PauseAfterClaimRepository(
                                outbox,
                                claimed,
                                continueFirstWorker,
                            ),
                        repository = harness.locationRepository,
                        tx = harness.tx,
                        backgroundScope = ApplicationBackgroundScope(),
                        batchSize = 1,
                    )
                val secondWorker =
                    VehicleLocationHistoryOutboxWorker(
                        outbox = outbox,
                        repository = harness.locationRepository,
                        tx = harness.tx,
                        backgroundScope = ApplicationBackgroundScope(),
                        batchSize = 1,
                    )

                val firstResult = async(Dispatchers.Default) { firstWorker.processBatchOnce() }
                try {
                    withTimeout(5.seconds) { claimed.await() }
                    assertEquals(1, secondWorker.processBatchOnce())
                } finally {
                    continueFirstWorker.complete(Unit)
                }
                assertEquals(1, firstResult.await())
            }

            assertEquals(2L, harness.countLocations())
            assertEquals(
                0L,
                harness.tx.transactional { VehicleLocationHistoryOutboxTable.selectAll().count() },
            )
        }
    }

    @Test
    fun `a permanent point failure is isolated while valid siblings are committed`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val startedAt = Instant.now().minusSeconds(10)
            val assignmentId = harness.seedActiveAssignment(vehicleId, startedAt)
            val updates = updates(vehicleId, assignmentId, startedAt, pointCount = 3)
            val outbox = harness.historyOutboxRepository
            harness.tx.transactional { outbox.enqueue(updates) }
            val worker =
                VehicleLocationHistoryOutboxWorker(
                    outbox = outbox,
                    repository = RejectOneSequenceRepository(harness.locationRepository, rejectedSequence = 2),
                    tx = harness.tx,
                    backgroundScope = ApplicationBackgroundScope(),
                    batchSize = 3,
                )

            assertEquals(3, worker.processBatchOnce())

            val persistedSequences =
                harness.tx.transactional {
                    VehicleLocationsTable
                        .selectAll()
                        .where { VehicleLocationsTable.assignmentId eq assignmentId }
                        .map { it[VehicleLocationsTable.locationSequence] }
                        .toSet()
                }
            assertEquals(setOf(1L, 3L), persistedSequences)
            val retainedFailure =
                harness.tx.transactional {
                    VehicleLocationHistoryOutboxTable
                        .selectAll()
                        .where {
                            (VehicleLocationHistoryOutboxTable.assignmentId eq assignmentId) and
                                (VehicleLocationHistoryOutboxTable.locationSequence eq 2L)
                        }.singleOrNull()
                }
            assertTrue(retainedFailure != null)
            assertTrue(retainedFailure[VehicleLocationHistoryOutboxTable.failedAt] != null)
            assertFalse(
                harness.tx.transactional {
                    outbox.claimBatch(outbox.currentDatabaseTime(), limit = 3).points.isNotEmpty()
                },
                "permanently failed points stay inspectable but are not claimed again",
            )
        }
    }

    @Test
    fun `missing partition 23514 triggers automatic partition provisioning and succeeds on retry in PostgreSQL`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val futureReceivedAt = Instant.now().plusSeconds(60L * 60 * 24 * 60)
            val assignmentId = harness.seedActiveAssignment(vehicleId, futureReceivedAt.minusSeconds(10))
            val partitionManager = PostgresVehicleLocationPartitionManager(harness.dataSource)
            val worker =
                VehicleLocationHistoryOutboxWorker(
                    outbox = harness.historyOutboxRepository,
                    repository = harness.locationRepository,
                    tx = harness.tx,
                    backgroundScope = ApplicationBackgroundScope(),
                    partitionManager = partitionManager,
                )
            val point =
                VehicleLocationUpdate(
                    vehicleId = vehicleId,
                    vendorUserId = 1L,
                    latitude = 47.4979,
                    longitude = 19.0402,
                    recordedAt = futureReceivedAt,
                    receivedAt = futureReceivedAt,
                    cellId = CellId("test-cell"),
                    sharesLocationWithCustomers = true,
                    assignmentId = assignmentId,
                    locationSequence = 1L,
                )

            harness.tx.transactional { harness.historyOutboxRepository.enqueue(listOf(point)) }

            assertEquals(1, worker.processBatchOnce())
            val failedCount =
                harness.tx.transactional {
                    VehicleLocationHistoryOutboxTable
                        .selectAll()
                        .where { VehicleLocationHistoryOutboxTable.failedAt.isNotNull() }
                        .count()
                }
            assertEquals(0L, failedCount, "missing partition must not permanently fail the outbox row")

            harness.tx.transactional {
                VehicleLocationHistoryOutboxTable.update {
                    it[nextAttemptAt] = Instant.EPOCH
                }
            }
            assertEquals(1, worker.processBatchOnce())
            assertEquals(1L, harness.countLocations())
            assertEquals(
                0L,
                harness.tx.transactional { VehicleLocationHistoryOutboxTable.selectAll().count() },
            )
        }
    }

    private class PgErrorOnPoisonedSequencesRepository(
        private val delegate: VehicleLocationRepository,
        private val poisonedSequences: Set<Long>,
    ) : VehicleLocationRepository by delegate {
        override suspend fun insertAllForCurrentReferences(updates: List<VehicleLocationUpdate>): Int {
            if (updates.any { it.locationSequence in poisonedSequences }) {
                TransactionManager.current().exec(
                    stmt =
                        """
                        DO $$
                        BEGIN
                            RAISE EXCEPTION 'poisoned batch constraint violation' USING ERRCODE = '22003';
                        END
                        $$;
                        """.trimIndent(),
                    explicitStatementType = StatementType.OTHER,
                )
            }
            return delegate.insertAllForCurrentReferences(updates)
        }
    }

    @Test
    fun `poisoned batch exceeding savepoint budget falls back via claimByIds micro-transactions in PostgreSQL`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val startedAt = Instant.now().minusSeconds(10)
            val assignmentId = harness.seedActiveAssignment(vehicleId, startedAt)
            val updates = updates(vehicleId, assignmentId, startedAt, pointCount = 40)
            val poisonedSequences = (1L..40L step 4).toSet()
            val healthySequences = (1L..40L).toSet() - poisonedSequences
            val outbox = harness.historyOutboxRepository
            harness.tx.transactional { outbox.enqueue(updates) }

            val worker =
                VehicleLocationHistoryOutboxWorker(
                    outbox = outbox,
                    repository = PgErrorOnPoisonedSequencesRepository(harness.locationRepository, poisonedSequences),
                    tx = harness.tx,
                    backgroundScope = ApplicationBackgroundScope(),
                    batchSize = 40,
                )

            assertEquals(40, worker.processBatchOnce())

            val persistedSequences =
                harness.tx.transactional {
                    VehicleLocationsTable
                        .selectAll()
                        .where { VehicleLocationsTable.assignmentId eq assignmentId }
                        .map { it[VehicleLocationsTable.locationSequence] }
                        .toSet()
                }
            assertEquals(healthySequences, persistedSequences)

            val failedSequences =
                harness.tx.transactional {
                    VehicleLocationHistoryOutboxTable
                        .selectAll()
                        .where {
                            (VehicleLocationHistoryOutboxTable.assignmentId eq assignmentId) and
                                VehicleLocationHistoryOutboxTable.failedAt.isNotNull()
                        }.map { it[VehicleLocationHistoryOutboxTable.locationSequence] }
                        .toSet()
                }
            assertEquals(poisonedSequences, failedSequences)

            assertFalse(
                harness.tx.transactional {
                    outbox.claimBatch(outbox.currentDatabaseTime(), limit = 50).points.isNotEmpty()
                },
                "all healthy rows must be deleted and poisoned rows dead-lettered",
            )
        }
    }

    @Test
    fun `malformed idempotency key rows are quarantined without blocking healthy batch siblings`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val startedAt = Instant.now().minusSeconds(10)
            val assignmentId = harness.seedActiveAssignment(vehicleId, startedAt)
            val outbox = harness.historyOutboxRepository
            val batch = updates(vehicleId, assignmentId, startedAt, pointCount = 2)
            harness.tx.transactional {
                outbox.enqueue(batch)
                VehicleLocationHistoryOutboxTable.update(
                    where = {
                        (VehicleLocationHistoryOutboxTable.assignmentId eq assignmentId) and
                            (VehicleLocationHistoryOutboxTable.locationSequence eq 1L)
                    },
                ) {
                    it[VehicleLocationHistoryOutboxTable.idempotencyKey] = "not-a-valid-uuid"
                }
            }
            val worker =
                VehicleLocationHistoryOutboxWorker(
                    outbox = outbox,
                    repository = harness.locationRepository,
                    tx = harness.tx,
                    backgroundScope = ApplicationBackgroundScope(),
                    batchSize = 10,
                )

            assertEquals(1, worker.processBatchOnce())
            assertEquals(1L, harness.countLocations())
            val failedRows =
                harness.tx.transactional {
                    VehicleLocationHistoryOutboxTable
                        .selectAll()
                        .where {
                            (VehicleLocationHistoryOutboxTable.assignmentId eq assignmentId) and
                                VehicleLocationHistoryOutboxTable.failedAt.isNotNull()
                        }.map { row ->
                            row[VehicleLocationHistoryOutboxTable.locationSequence] to
                                row[VehicleLocationHistoryOutboxTable.lastFailureType]
                        }
                }
            assertEquals(listOf(1L to INVALID_IDEMPOTENCY_KEY_FAILURE), failedRows)
        }
    }

    private fun updates(
        vehicleId: Long,
        assignmentId: Long,
        recordedAt: Instant,
        pointCount: Int,
    ) = List(pointCount) { index ->
        VehicleLocationUpdate(
            vehicleId = vehicleId,
            vendorUserId = 1,
            latitude = 47.4979 + index * 0.000001,
            longitude = 19.0402,
            recordedAt = recordedAt.plusMillis(index.toLong()),
            cellId = CellId("test-cell"),
            sharesLocationWithCustomers = true,
            assignmentId = assignmentId,
            locationSequence = index + 1L,
            receivedAt = recordedAt.plusMillis(index.toLong()),
        )
    }
}
