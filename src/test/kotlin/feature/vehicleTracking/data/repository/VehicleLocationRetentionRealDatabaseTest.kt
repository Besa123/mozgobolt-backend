/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.repository

import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.vehicleTracking.VehicleTrackingTestHarness
import com.mozgobolt.feature.vehicleTracking.data.database.UserLocationErasureQueueTable
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationsTable
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.service.LOCATION_RETENTION_PERIOD
import com.mozgobolt.feature.vehicleTracking.service.VehicleLocationRetentionPurger
import com.mozgobolt.feature.vehicleTracking.withRealVehicleTrackingDatabase
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.days
import kotlin.time.toJavaDuration

/**
 * [VehicleLocationRetentionPurgerTest] proves the *purger*'s loop/scope behavior against a fake
 * repository; this proves the actual join/delete query behaves correctly against a real Postgres
 * — the exact class of bug CLAUDE.md calls out: invisible to unit-test fakes, only caught by a
 * real DB (a wrong join direction, a boundary comparison off by one, `inList` on an empty
 * collection generating invalid SQL, etc. would all pass a fake-repository test trivially).
 */
class VehicleLocationRetentionRealDatabaseTest {
    private fun VehicleTrackingTestHarness.now() = Instant.now()

    @Test
    fun `retention purger clears expired history and staged points together`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val databaseNow = harness.tx.transactional { harness.historyOutboxRepository.currentDatabaseTime() }
            val vehicleId = harness.seedVehicle()
            val endedAt = databaseNow.minus((LOCATION_RETENTION_PERIOD + 1.days).toJavaDuration())
            val assignmentId = harness.seedEndedAssignment(vehicleId, endedAt)
            harness.seedLocation(vehicleId, assignmentId, endedAt)
            harness.seedHistoryOutboxPoints(vehicleId, assignmentId, endedAt)

            val purger =
                VehicleLocationRetentionPurger(
                    repository = harness.locationRepository,
                    outbox = harness.historyOutboxRepository,
                    tx = harness.tx,
                    backgroundScope = ApplicationBackgroundScope(),
                )

            assertEquals(2, purger.purge())
            assertEquals(0, harness.countLocationsForAssignment(assignmentId))
            assertEquals(0, harness.countHistoryOutboxPointsForAssignment(assignmentId))
        }
    }

    @Test
    fun `retention purger preserves staged points for active assignments`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val databaseNow = harness.tx.transactional { harness.historyOutboxRepository.currentDatabaseTime() }
            val vehicleId = harness.seedVehicle()
            val startedAt = databaseNow.minus((LOCATION_RETENTION_PERIOD * 2).toJavaDuration())
            val assignmentId = harness.seedActiveAssignment(vehicleId, startedAt)
            harness.seedLocation(vehicleId, assignmentId, startedAt)
            harness.seedHistoryOutboxPoints(vehicleId, assignmentId, startedAt)

            val purger =
                VehicleLocationRetentionPurger(
                    repository = harness.locationRepository,
                    outbox = harness.historyOutboxRepository,
                    tx = harness.tx,
                    backgroundScope = ApplicationBackgroundScope(),
                )

            assertEquals(0, purger.purge())
            assertEquals(1, harness.countLocationsForAssignment(assignmentId))
            assertEquals(1, harness.countHistoryOutboxPointsForAssignment(assignmentId))
        }
    }

    @Test
    fun `a session that ended well past the retention window has its points purged`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val endedAt = harness.now().minus((LOCATION_RETENTION_PERIOD + 1.days).toJavaDuration())
            val assignmentId = harness.seedEndedAssignment(vehicleId, endedAt)
            harness.seedLocation(vehicleId, assignmentId, endedAt)

            val cutoff = harness.now().minus(LOCATION_RETENTION_PERIOD.toJavaDuration())
            val deleted = harness.tx.transactional { harness.locationRepository.purgeOlderThan(cutoff) }

            assertEquals(1, deleted)
            assertEquals(0, harness.countLocationsForAssignment(assignmentId))
        }
    }

    @Test
    fun `a session that ended just within the retention window survives`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val endedAt = harness.now().minus((LOCATION_RETENTION_PERIOD - 1.days).toJavaDuration())
            val assignmentId = harness.seedEndedAssignment(vehicleId, endedAt)
            harness.seedLocation(vehicleId, assignmentId, endedAt)

            val cutoff = harness.now().minus(LOCATION_RETENTION_PERIOD.toJavaDuration())
            val deleted = harness.tx.transactional { harness.locationRepository.purgeOlderThan(cutoff) }

            assertEquals(0, deleted)
            assertEquals(1, harness.countLocationsForAssignment(assignmentId))
        }
    }

    @Test
    fun `a still-active session's points are never purged, no matter how old`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val veryOldStart = harness.now().minus((LOCATION_RETENTION_PERIOD * 10).toJavaDuration())
            val assignmentId = harness.seedActiveAssignment(vehicleId, veryOldStart)
            harness.seedLocation(vehicleId, assignmentId, veryOldStart)

            val cutoff = harness.now().minus(LOCATION_RETENTION_PERIOD.toJavaDuration())
            val deleted = harness.tx.transactional { harness.locationRepository.purgeOlderThan(cutoff) }

            assertEquals(0, deleted, "an active session (ended_at IS NULL) must never be purged")
            assertEquals(1, harness.countLocationsForAssignment(assignmentId))
        }
    }

    @Test
    fun `a location row with no assignment_id falls back to its own recordedAt against the same cutoff`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val staleRecordedAt = harness.now().minus((LOCATION_RETENTION_PERIOD + 1.days).toJavaDuration())
            harness.seedLocation(vehicleId, assignmentId = null, recordedAt = staleRecordedAt)

            val cutoff = harness.now().minus(LOCATION_RETENTION_PERIOD.toJavaDuration())
            val deleted = harness.tx.transactional { harness.locationRepository.purgeOlderThan(cutoff) }

            assertEquals(1, deleted, "a defensive assignment_id IS NULL row must still fall back to recordedAt")
            assertEquals(0, harness.countLocationsForAssignment(null))
        }
    }

    @Test
    fun `points at the exact retention cutoff survive until the cutoff advances`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val cutoff = Instant.parse("2026-01-01T00:00:00Z")
            val assignmentId = harness.seedEndedAssignment(vehicleId, cutoff)
            harness.seedLocation(vehicleId, assignmentId, cutoff.plusSeconds(5))
            harness.seedLocation(vehicleId, assignmentId = null, recordedAt = cutoff)

            val atCutoff = harness.tx.transactional { harness.locationRepository.purgeOlderThan(cutoff) }
            assertEquals(0, atCutoff, "the purge boundary is exclusive")
            assertEquals(1, harness.countLocationsForAssignment(assignmentId))
            assertEquals(1, harness.countLocationsForAssignment(null))

            val justPastCutoff =
                harness.tx.transactional {
                    harness.locationRepository.purgeOlderThan(cutoff.plusMillis(1))
                }
            assertEquals(2, justPastCutoff)
            assertEquals(0, harness.countLocationsForAssignment(assignmentId))
            assertEquals(0, harness.countLocationsForAssignment(null))
        }
    }

    @Test
    fun `purging with nothing stale deletes nothing and does not error on an empty candidate set`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val cutoff = harness.now().minus(LOCATION_RETENTION_PERIOD.toJavaDuration())

            val deleted = harness.tx.transactional { harness.locationRepository.purgeOlderThan(cutoff) }

            assertEquals(0, deleted)
        }
    }

    @Test
    fun `deleting a user enqueues O(1) async erasure and drains over 1000 assigned and unassigned rows in chunks`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val deletedVendorId =
                harness.tx.transactional {
                    UsersTable.insertAndGetId { row ->
                        row[UsersTable.email] = "erasure-vendor-${UUID.randomUUID()}@example.com"
                        row[UsersTable.name] = "Erasure Vendor"
                        row[UsersTable.passwordHash] = UUID.randomUUID().toString()
                        row[UsersTable.role] = UserRole.VENDOR
                    }.value
                }
            val now = Instant.now()
            harness.ensurePartitionFor(now)

            // Seed 650 assigned + 600 unassigned points for deletedVendorId (1250 > 1000 chunk limit)
            // plus 5 points for user 2 that must remain untouched.
            val activeAssignmentId = harness.seedActiveAssignment(vehicleId, now.minusSeconds(3_600), deletedVendorId)
            val assignedUpdates =
                (1..650).map { seq ->
                    VehicleLocationUpdate(
                        vehicleId = vehicleId,
                        vendorUserId = deletedVendorId,
                        assignmentId = activeAssignmentId,
                        latitude = 47.4979,
                        longitude = 19.0402,
                        recordedAt = now.minusSeconds(1_800).plusMillis(seq.toLong()),
                        receivedAt = now,
                        locationSequence = seq.toLong(),
                        cellId = CellId("891e204088fffff"),
                        idempotencyKey = UUID.randomUUID(),
                    )
                }
            val unassignedUpdates =
                (1..600).map { idx ->
                    VehicleLocationUpdate(
                        vehicleId = vehicleId,
                        vendorUserId = deletedVendorId,
                        assignmentId = null,
                        latitude = 47.4979,
                        longitude = 19.0402,
                        recordedAt = now.minusSeconds(1_200).plusMillis(idx.toLong()),
                        receivedAt = now,
                        cellId = CellId("891e204088fffff"),
                        idempotencyKey = UUID.randomUUID(),
                    )
                }
            val retainedUserUpdates =
                (1..5).map { idx ->
                    VehicleLocationUpdate(
                        vehicleId = vehicleId,
                        vendorUserId = 2L,
                        assignmentId = null,
                        latitude = 47.5000,
                        longitude = 19.0500,
                        recordedAt = now.minusSeconds(600).plusMillis(idx.toLong()),
                        receivedAt = now,
                        cellId = CellId("891e204088fffff"),
                        idempotencyKey = UUID.randomUUID(),
                    )
                }
            harness.tx.transactional {
                harness.locationRepository.insertAll(assignedUpdates + unassignedUpdates + retainedUserUpdates)
            }

            // Delete the user; O(1) trigger queues deletedVendorId without failing on unassigned FK.
            assertEquals(
                1,
                harness.tx.transactional {
                    setSystemRlsScopeInCurrentTransaction()
                    UsersTable.deleteWhere { UsersTable.id eq deletedVendorId }
                },
            )
            assertEquals(
                listOf(deletedVendorId),
                harness.tx.transactional {
                    UserLocationErasureQueueTable.selectAll().map { it[UserLocationErasureQueueTable.userId] }
                },
            )

            // Also insert an orphaned assigned row directly (simulating out-of-band/queued cleanup)
            // and drain via VehicleLocationRetentionPurger in bounded chunks of 500.
            val purger =
                VehicleLocationRetentionPurger(
                    repository = harness.locationRepository,
                    outbox = harness.historyOutboxRepository,
                    tx = harness.tx,
                    backgroundScope = ApplicationBackgroundScope(),
                    batchSize = 500,
                )
            val erasedByQueue = purger.drainUserErasureQueue()
            assertEquals(
                1_250,
                erasedByQueue,
                "650 assigned + 600 unassigned rows remain after cascade removal and erase in chunks",
            )
            assertEquals(
                0L,
                harness.tx.transactional { UserLocationErasureQueueTable.selectAll().count() },
                "queue entry must be removed once 0 rows remain for the user",
            )
            assertEquals(
                0L,
                harness.tx.transactional {
                    VehicleLocationsTable
                        .selectAll()
                        .where { VehicleLocationsTable.vendorUserId eq deletedVendorId }
                        .count()
                },
            )
            assertEquals(5L, harness.countLocations())
        }
    }

    @Test
    fun `chunked retention purge deletes more than 1000 expired rows across separate batches`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val endedAt = harness.now().minus((LOCATION_RETENTION_PERIOD + 1.days).toJavaDuration())
            val assignmentId = harness.seedEndedAssignment(vehicleId, endedAt)
            harness.ensurePartitionFor(endedAt)
            val expiredUpdates =
                (1..1_150).map { seq ->
                    VehicleLocationUpdate(
                        vehicleId = vehicleId,
                        vendorUserId = 1L,
                        assignmentId = assignmentId,
                        latitude = 47.4979,
                        longitude = 19.0402,
                        recordedAt = endedAt.minusSeconds(1_200).plusMillis(seq.toLong()),
                        receivedAt = endedAt,
                        locationSequence = seq.toLong(),
                        cellId = CellId("891e204088fffff"),
                        idempotencyKey = UUID.randomUUID(),
                    )
                }
            harness.tx.transactional { harness.locationRepository.insertAll(expiredUpdates) }

            val purger =
                VehicleLocationRetentionPurger(
                    repository = harness.locationRepository,
                    outbox = harness.historyOutboxRepository,
                    tx = harness.tx,
                    backgroundScope = ApplicationBackgroundScope(),
                    batchSize = 500,
                )

            assertEquals(1_150, purger.purge())
            assertEquals(0, harness.countLocationsForAssignment(assignmentId))
        }
    }
}
