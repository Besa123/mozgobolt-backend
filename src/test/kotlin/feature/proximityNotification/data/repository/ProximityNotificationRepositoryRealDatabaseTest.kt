/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.data.repository

import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.proximityNotification.domain.ProximityChunkSequenceFence
import com.mozgobolt.feature.proximityNotification.domain.ProximityNotificationClaimResult
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertBatch
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertPoint
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityNotificationCandidate
import com.mozgobolt.feature.savedLocation.data.repository.SavedLocationRepositoryI
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.sql.SQLException
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Exercises the database-backed notification claim and the ownership/cascade relationships that
 * cannot be proved by [ProximityAlertServiceITest]'s fake repositories.
 */
class ProximityNotificationRepositoryRealDatabaseTest {
    private data class ReservedSequenceRange(
        val assignmentId: Long,
        val firstSequence: Long,
        val pointCount: Int,
    ) {
        val latestSequence: Long
            get() = firstSequence + pointCount - 1

        fun point(offset: Int): ProximityAlertPoint =
            ProximityAlertPoint(
                locationSequence = firstSequence + offset,
                geoPoint = GeoPoint(47.4979, 19.0402),
            )

        fun batch(vehicleId: Long): ProximityAlertBatch =
            ProximityAlertBatch(
                vehicleId = vehicleId,
                assignmentId = assignmentId,
                companyId = 1,
                latestReservedLocationSequence = latestSequence,
                points = List(pointCount, ::point),
            )
    }

    private suspend fun reserveSequences(
        tx: TransactionalRunner,
        vehicleId: Long,
        pointCount: Int,
    ): ReservedSequenceRange =
        tx.transactional {
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val assignment =
                assignmentRepository.startAssignment(
                    vehicleId = vehicleId,
                    vendorUserId = 1,
                    startedAt = Instant.parse("2026-01-01T00:00:00Z"),
                ) ?: error("failed to create a proximity sequence test assignment")
            val reservation =
                assignmentRepository.reserveTelemetrySequences(
                    assignmentId = assignment.id,
                    vendorUserId = 1,
                    sessionFamilyId = "proximity-sequence-test",
                    pointCount = pointCount,
                ) ?: error("failed to reserve proximity test sequences")
            ReservedSequenceRange(
                assignmentId = assignment.id,
                firstSequence = reservation.firstSequence,
                pointCount = pointCount,
            )
        }

    private suspend fun lastProximitySequence(
        tx: TransactionalRunner,
        assignmentId: Long,
    ): Long =
        tx.transactional {
            VehicleAssignmentsTable
                .select(VehicleAssignmentsTable.lastProximitySequence)
                .where { VehicleAssignmentsTable.id eq assignmentId }
                .single()[VehicleAssignmentsTable.lastProximitySequence]
        }

    @Test
    fun `failed savepoint write rolls back locally and leaves the outer transaction usable`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val transientEmail = "savepoint-rolled-back@example.com"
            val survivingEmail = "savepoint-survivor@example.com"

            tx.transactional {
                runSuspendCatching {
                    tx.savepoint {
                        UsersTable.insert {
                            it[UsersTable.email] = transientEmail
                            it[UsersTable.name] = "Transient Savepoint User"
                            it[UsersTable.passwordHash] = "unused"
                            it[UsersTable.role] = UserRole.BUYER
                        }
                        UsersTable.insert {
                            it[UsersTable.email] = "test-user-1@example.com"
                            it[UsersTable.name] = "Duplicate User"
                            it[UsersTable.passwordHash] = "unused"
                            it[UsersTable.role] = UserRole.BUYER
                        }
                    }
                }.fold(
                    onSuccess = { error("The duplicate email should violate the unique constraint") },
                    onError = {},
                )

                UsersTable.insert {
                    it[UsersTable.email] = survivingEmail
                    it[UsersTable.name] = "Savepoint Survivor"
                    it[UsersTable.passwordHash] = "unused"
                    it[UsersTable.role] = UserRole.BUYER
                }
            }

            val persistedCounts =
                tx.transactional {
                    listOf(transientEmail, survivingEmail).map { email ->
                        UsersTable
                            .selectAll()
                            .where { UsersTable.email eq email }
                            .count()
                    }
                }
            assertEquals(0L, persistedCounts[0])
            assertEquals(1L, persistedCounts[1])
        }
    }

    @Test
    fun `concurrent first-time claims produce exactly one notification winner`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (savedLocationId, vehicleId) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "FamilyFrost",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Proximity Truck",
                            licensePlate = "PROX-1",
                        )!!
                    val savedLocation =
                        SavedLocationRepositoryI().create(
                            userId = 1,
                            label = "Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    savedLocation.id to vehicle.id
                }

            val now = Instant.parse("2026-01-01T00:00:00Z")
            val sequenceRange = reserveSequences(tx, vehicleId, pointCount = 1)
            val batch = sequenceRange.batch(vehicleId)
            val candidate = ProximityNotificationCandidate(1, savedLocationId)
            val outcomes =
                raceBatchClaims(
                    tx = tx,
                    repository = repository,
                    batch = batch,
                    point = sequenceRange.point(0),
                    candidates = listOf(candidate),
                    attemptedAt = now,
                    cooldownCutoff = now.minusSeconds(30 * 60),
                )

            assertEquals(
                1,
                outcomes.count { it == setOf(savedLocationId) },
                "exactly one concurrent first-time claim should be allowed: $outcomes",
            )
            assertEquals(1, outcomes.count { it.isEmpty() })

            val survivingRecord =
                tx.transactional { repository.find(1, savedLocationId, vehicleId) }
            assertNotNull(survivingRecord, "the winning claim must persist its triple")
            assertEquals(now.epochSecond, survivingRecord.lastAttemptedAt.epochSecond)
        }
    }

    @Test
    fun `find, recordEntryAttempted, and markOutside round-trip correctly against a real database`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (savedLocationId, vehicleId) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "FamilyFrost",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Proximity Truck",
                            licensePlate = "PROX-2",
                        )!!
                    val savedLocation =
                        SavedLocationRepositoryI().create(
                            userId = 1,
                            label = "Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    savedLocation.id to vehicle.id
                }
            val sequenceRange = reserveSequences(tx, vehicleId, pointCount = 1)
            val batch = sequenceRange.batch(vehicleId)

            assertTrue(tx.transactional { repository.find(1, savedLocationId, vehicleId) } == null)

            val attemptedAt = Instant.now()
            val afterEntry =
                tx.transactional {
                    repository.recordEntryAttempted(1, savedLocationId, vehicleId, attemptedAt)
                    repository.find(1, savedLocationId, vehicleId)
                }
            assertNotNull(afterEntry)
            assertTrue(afterEntry.currentlyInside)
            assertEquals(attemptedAt.epochSecond, afterEntry.lastAttemptedAt.epochSecond)

            val afterExit =
                tx.transactional {
                    repository.markOutside(batch, sequenceRange.point(0), listOf(savedLocationId))
                    repository.find(1, savedLocationId, vehicleId)
                }
            assertNotNull(afterExit)
            assertTrue(!afterExit.currentlyInside)
            assertEquals(
                attemptedAt.epochSecond,
                afterExit.lastAttemptedAt.epochSecond,
                "leaving must not touch lastAttemptedAt",
            )
        }
    }

    @Test
    fun `markOutside updates only requested rows and its sequence fence is reusable by an inside claim`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val fixture =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Batch Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicles = VehicleRepositoryI()
                    val savedLocations = SavedLocationRepositoryI()

                    suspend fun savedLocationId(label: String) =
                        savedLocations.create(1, label, 47.4979, 19.0402, 1.0).id
                    BatchFixture(
                        vehicleId = vehicles.create(company.id, "Batch Truck", "PROX-BATCH-1")!!.id,
                        otherVehicleId = vehicles.create(company.id, "Other Truck", "PROX-BATCH-2")!!.id,
                        leaving = listOf(savedLocationId("Home"), savedLocationId("Work")),
                        staying = savedLocationId("Park"),
                    )
                }
            val sequenceRange = reserveSequences(tx, fixture.vehicleId, pointCount = 1)
            val batch = sequenceRange.batch(fixture.vehicleId)
            val attemptedAt = Instant.now()
            tx.transactional {
                (fixture.leaving + fixture.staying).forEach {
                    repository.recordEntryAttempted(1, it, fixture.vehicleId, attemptedAt)
                }
                repository.recordEntryAttempted(1, fixture.leaving.first(), fixture.otherVehicleId, attemptedAt)
            }

            val claimedWhileMarkingOutside =
                tx.transactional {
                    repository.markOutside(batch, sequenceRange.point(0), emptyList())
                    val sequenceFence =
                        assertNotNull(
                            repository.markOutside(batch, sequenceRange.point(0), fixture.leaving),
                        )
                    repository
                        .claimEntryNotifications(
                            batch = batch,
                            point = sequenceRange.point(0),
                            candidates =
                                listOf(
                                    ProximityNotificationCandidate(
                                        buyerUserId = 1,
                                        savedLocationId = fixture.staying,
                                    ),
                                ),
                            attemptedAt = attemptedAt,
                            cooldownCutoff = attemptedAt,
                            sequenceFence = sequenceFence,
                        ).claimedLocationIds
                }
            assertEquals(setOf(fixture.staying), claimedWhileMarkingOutside)

            suspend fun isInside(
                savedLocationId: Long,
                vehicleId: Long,
            ) = tx.transactional { repository.find(1, savedLocationId, vehicleId) }!!.currentlyInside
            assertTrue(
                fixture.leaving.none { isInside(it, fixture.vehicleId) },
                "requested locations are marked outside",
            )
            assertTrue(isInside(fixture.staying, fixture.vehicleId), "an unrequested location is untouched")
            assertTrue(isInside(fixture.leaving.first(), fixture.otherVehicleId), "another vehicle is untouched")
            assertEquals(
                attemptedAt.epochSecond,
                tx
                    .transactional {
                        repository.find(
                            1,
                            fixture.leaving.first(),
                            fixture.vehicleId,
                        )
                    }!!
                    .lastAttemptedAt.epochSecond,
                "leaving must not touch lastAttemptedAt",
            )
        }
    }

    private data class BatchFixture(
        val vehicleId: Long,
        val otherVehicleId: Long,
        val leaving: List<Long>,
        val staying: Long,
    )

    @Test
    fun `concurrent claims after cooldown allow only one reminder`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (savedLocationId, vehicleId) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Cooldown Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Cooldown Truck",
                            licensePlate = "PROX-COOLDOWN",
                        )!!
                    val savedLocation =
                        SavedLocationRepositoryI().create(
                            userId = 1,
                            label = "Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    savedLocation.id to vehicle.id
                }
            val lastAttemptedAt = Instant.parse("2026-01-01T00:00:00Z")
            val now = lastAttemptedAt.plusSeconds(30 * 60)
            tx.transactional {
                repository.recordEntryAttempted(1, savedLocationId, vehicleId, lastAttemptedAt)
            }
            val sequenceRange = reserveSequences(tx, vehicleId, pointCount = 1)
            val batch = sequenceRange.batch(vehicleId)

            val outcomes =
                raceBatchClaims(
                    tx = tx,
                    repository = repository,
                    batch = batch,
                    point = sequenceRange.point(0),
                    candidates = listOf(ProximityNotificationCandidate(1, savedLocationId)),
                    attemptedAt = now,
                    cooldownCutoff = lastAttemptedAt,
                )

            assertEquals(
                1,
                outcomes.count { it == setOf(savedLocationId) },
                "only one concurrent caller may claim the elapsed cooldown: $outcomes",
            )
            assertEquals(1, outcomes.count { it.isEmpty() })
            assertEquals(
                now.epochSecond,
                tx.transactional {
                    repository.find(1, savedLocationId, vehicleId)?.lastAttemptedAt?.epochSecond
                },
            )
        }
    }

    @Test
    fun `entry claim respects the exact cooldown cutoff and immediate re-entry`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (savedLocationId, vehicleId) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Boundary Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Boundary Truck",
                            licensePlate = "PROX-BOUNDARY",
                        )!!
                    val savedLocation =
                        SavedLocationRepositoryI().create(
                            userId = 1,
                            label = "Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    savedLocation.id to vehicle.id
                }
            val initial = Instant.parse("2026-01-01T00:00:00Z")
            tx.transactional { repository.recordEntryAttempted(1, savedLocationId, vehicleId, initial) }
            val sequenceRange = reserveSequences(tx, vehicleId, pointCount = 4)
            val batch = sequenceRange.batch(vehicleId)
            val candidate = ProximityNotificationCandidate(1, savedLocationId)

            assertEquals(
                ProximityNotificationClaimResult.Processed(emptySet()),
                tx.transactional {
                    repository.claimEntryNotifications(
                        batch = batch,
                        point = sequenceRange.point(0),
                        candidates = listOf(candidate),
                        attemptedAt = initial.plusSeconds(1),
                        cooldownCutoff = initial.minusMillis(1),
                    )
                },
                "a last notification newer than the cutoff must suppress a reminder",
            )
            assertEquals(
                setOf(savedLocationId),
                tx.transactional {
                    repository
                        .claimEntryNotifications(
                            batch = batch,
                            point = sequenceRange.point(1),
                            candidates = listOf(candidate),
                            attemptedAt = initial.plusSeconds(2),
                            cooldownCutoff = initial,
                        ).claimedLocationIds
                },
                "equality with the cutoff means the cooldown has elapsed",
            )

            tx.transactional {
                repository.markOutside(batch, sequenceRange.point(2), listOf(savedLocationId))
            }
            assertEquals(
                setOf(savedLocationId),
                tx.transactional {
                    repository
                        .claimEntryNotifications(
                            batch = batch,
                            point = sequenceRange.point(3),
                            candidates = listOf(candidate),
                            attemptedAt = initial.plusSeconds(3),
                            cooldownCutoff = initial.plusSeconds(2),
                        ).claimedLocationIds
                },
                "re-entry must claim even when the cooldown has not elapsed",
            )
        }
    }

    @Test
    fun `batch claims preserve cooldown exit and re-entry semantics`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (vehicleId, candidates) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Batch Claim Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Batch Claim Truck",
                            licensePlate = "PROX-BATCH-CLAIM",
                        )!!
                    val savedLocationRepository = SavedLocationRepositoryI()
                    val firstLocation =
                        savedLocationRepository.create(
                            userId = 1,
                            label = "Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    val secondLocation =
                        savedLocationRepository.create(
                            userId = 2,
                            label = "Work",
                            latitude = 47.5,
                            longitude = 19.05,
                            radiusKm = 1.0,
                        )
                    vehicle.id to
                        listOf(
                            ProximityNotificationCandidate(1, firstLocation.id),
                            ProximityNotificationCandidate(2, secondLocation.id),
                        )
                }
            val locationIds = candidates.map(ProximityNotificationCandidate::savedLocationId).toSet()
            val sequenceRange = reserveSequences(tx, vehicleId, pointCount = 5)
            val batch = sequenceRange.batch(vehicleId)
            val initial = Instant.parse("2026-01-01T00:00:00Z")
            val initialCutoff = initial.minusSeconds(30 * 60)

            assertEquals(
                locationIds,
                tx.transactional {
                    repository
                        .claimEntryNotifications(
                            batch = batch,
                            point = sequenceRange.point(0),
                            candidates = candidates,
                            attemptedAt = initial,
                            cooldownCutoff = initialCutoff,
                        ).claimedLocationIds
                },
            )
            val suppressedClaim =
                tx.transactional {
                    repository.claimEntryNotifications(
                        batch = batch,
                        point = sequenceRange.point(1),
                        candidates = candidates,
                        attemptedAt = initial.plusSeconds(1),
                        cooldownCutoff = initialCutoff,
                    )
                }
            assertEquals(ProximityNotificationClaimResult.Processed(emptySet()), suppressedClaim)

            val reenteredLocationId = candidates.first().savedLocationId
            tx.transactional {
                repository.markOutside(batch, sequenceRange.point(2), listOf(reenteredLocationId))
            }
            assertEquals(
                setOf(reenteredLocationId),
                tx.transactional {
                    repository
                        .claimEntryNotifications(
                            batch = batch,
                            point = sequenceRange.point(3),
                            candidates = candidates,
                            attemptedAt = initial.plusSeconds(2),
                            cooldownCutoff = initialCutoff,
                        ).claimedLocationIds
                },
            )

            val cooldownBoundary = initial.plusSeconds(30 * 60 + 2)
            assertEquals(
                locationIds,
                tx.transactional {
                    repository
                        .claimEntryNotifications(
                            batch = batch,
                            point = sequenceRange.point(4),
                            candidates = candidates,
                            attemptedAt = cooldownBoundary,
                            cooldownCutoff = cooldownBoundary.minusSeconds(30 * 60),
                        ).claimedLocationIds
                },
            )
        }
    }

    @Test
    fun `a newer reserved batch fences a delayed older batch`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (vehicleId, savedLocationId) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Reserved Sequence Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Reserved Sequence Truck",
                            licensePlate = "PROX-RES-SEQ",
                        )!!
                    val savedLocation =
                        SavedLocationRepositoryI().create(
                            userId = 1,
                            label = "Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    vehicle.id to savedLocation.id
                }
            val sequenceRange = reserveSequences(tx, vehicleId, pointCount = 2)
            val olderPoint = sequenceRange.point(0)
            val olderBatch =
                ProximityAlertBatch(
                    vehicleId = vehicleId,
                    assignmentId = sequenceRange.assignmentId,
                    companyId = 1,
                    latestReservedLocationSequence = olderPoint.locationSequence,
                    points = listOf(olderPoint),
                )
            val latestBatch = sequenceRange.batch(vehicleId)
            val candidate = ProximityNotificationCandidate(1, savedLocationId)
            val attemptedAt = Instant.parse("2026-01-01T00:00:00Z")

            val currentClaims =
                tx.transactional {
                    repository
                        .claimEntryNotifications(
                            batch = latestBatch,
                            point = sequenceRange.point(1),
                            candidates = listOf(candidate),
                            attemptedAt = attemptedAt,
                            cooldownCutoff = attemptedAt.minusSeconds(30 * 60),
                        ).claimedLocationIds
                }
            assertEquals(setOf(savedLocationId), currentClaims)
            assertEquals(2L, lastProximitySequence(tx, sequenceRange.assignmentId))

            val staleClaims =
                tx.transactional {
                    repository.claimEntryNotifications(
                        batch = olderBatch,
                        point = olderPoint,
                        candidates = listOf(candidate),
                        attemptedAt = attemptedAt,
                        cooldownCutoff = attemptedAt.minusSeconds(30 * 60),
                    )
                }
            assertEquals(ProximityNotificationClaimResult.Stale, staleClaims)
            assertEquals(2L, lastProximitySequence(tx, sequenceRange.assignmentId))
        }
    }

    @Test
    fun `async sequential batches can evaluate earlier reservations after later reservations arrive`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (vehicleId, savedLocationId) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Async Sequence Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Async Sequence Truck",
                            licensePlate = "PROX-ASYNC-SEQ",
                        )!!
                    val savedLocation =
                        SavedLocationRepositoryI().create(
                            userId = 1,
                            label = "Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    vehicle.id to savedLocation.id
                }
            val sequenceRange = reserveSequences(tx, vehicleId, pointCount = 2)
            val batch1 =
                ProximityAlertBatch(
                    vehicleId = vehicleId,
                    assignmentId = sequenceRange.assignmentId,
                    companyId = 1,
                    latestReservedLocationSequence = sequenceRange.point(0).locationSequence,
                    points = listOf(sequenceRange.point(0)),
                )
            val batch2 = sequenceRange.batch(vehicleId)
            val candidate = ProximityNotificationCandidate(1, savedLocationId)
            val attemptedAt = Instant.parse("2026-01-01T00:00:00Z")

            val firstBatchClaims =
                tx.transactional {
                    repository
                        .claimEntryNotifications(
                            batch = batch1,
                            point = sequenceRange.point(0),
                            candidates = listOf(candidate),
                            attemptedAt = attemptedAt,
                            cooldownCutoff = attemptedAt.minusSeconds(30 * 60),
                        ).claimedLocationIds
                }
            assertEquals(setOf(savedLocationId), firstBatchClaims)
            assertEquals(1L, lastProximitySequence(tx, sequenceRange.assignmentId))

            val secondBatchClaims =
                tx.transactional {
                    repository
                        .claimEntryNotifications(
                            batch = batch2,
                            point = sequenceRange.point(1),
                            candidates = listOf(candidate),
                            attemptedAt = attemptedAt.plusSeconds(5),
                            cooldownCutoff = attemptedAt.minusSeconds(30 * 60),
                        ).claimedLocationIds
                }
            assertEquals(emptySet(), secondBatchClaims)
            assertEquals(2L, lastProximitySequence(tx, sequenceRange.assignmentId))
        }
    }

    @Test
    fun `a proximity fence blocks newer reservations until its transaction commits`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (vehicleId, savedLocationId, staleLocationId) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Fence Lock Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Fence Lock Truck",
                            licensePlate = "PROX-FENCE-LOCK",
                        )!!
                    val savedLocation =
                        SavedLocationRepositoryI().create(
                            userId = 1,
                            label = "Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    val staleLocation =
                        SavedLocationRepositoryI().create(
                            userId = 1,
                            label = "Work",
                            latitude = 47.5,
                            longitude = 19.05,
                            radiusKm = 1.0,
                        )
                    Triple(vehicle.id, savedLocation.id, staleLocation.id)
                }
            val sequenceRange = reserveSequences(tx, vehicleId, pointCount = 1)
            val batch = sequenceRange.batch(vehicleId)
            val point = sequenceRange.point(0)
            val candidate = ProximityNotificationCandidate(1, savedLocationId)
            val attemptedAt = Instant.parse("2026-01-01T00:00:00Z")

            coroutineScope {
                val fenceTransactionReady = CompletableDeferred<Pair<Int, ProximityChunkSequenceFence>>()
                val releaseFenceTransaction = CompletableDeferred<Unit>()
                val fenceTransaction =
                    async {
                        tx.transactional {
                            val fence = repository.createChunkSequenceFence(batch, listOf(point))
                            val markedFence =
                                tx.savepoint {
                                    repository.markOutside(
                                        batch = batch,
                                        point = point,
                                        savedLocationIds = listOf(savedLocationId),
                                        sequenceFence = fence,
                                    )
                                }
                            assertTrue(markedFence === fence)
                            fence.recordProcessed(point)
                            val claimResult =
                                tx.savepoint {
                                    repository.claimEntryNotifications(
                                        batch = batch,
                                        point = point,
                                        candidates = listOf(candidate),
                                        attemptedAt = attemptedAt,
                                        cooldownCutoff = attemptedAt.minusSeconds(30 * 60),
                                        sequenceFence = fence,
                                    )
                                }
                            assertEquals(
                                ProximityNotificationClaimResult.Processed(setOf(savedLocationId)),
                                claimResult,
                            )
                            fence.recordProcessed(point)
                            assertTrue(repository.persistChunkSequenceFence(batch, fence))
                            fenceTransactionReady.complete(currentPostgresBackendPid() to fence)
                            releaseFenceTransaction.await()
                        }
                    }

                try {
                    val (fenceBackendPid, fence) = withTimeout(5_000) { fenceTransactionReady.await() }
                    val reservationBackendPid = CompletableDeferred<Int>()
                    val newerReservation =
                        async {
                            tx.transactional {
                                reservationBackendPid.complete(currentPostgresBackendPid())
                                VehicleAssignmentRepositoryI().reserveTelemetrySequences(
                                    assignmentId = sequenceRange.assignmentId,
                                    vendorUserId = 1,
                                    sessionFamilyId = "proximity-sequence-test",
                                    pointCount = 1,
                                )
                            }
                        }
                    val waitingBackendPid = withTimeout(5_000) { reservationBackendPid.await() }

                    awaitPostgresLockWait(
                        tx = tx,
                        waitingBackendPid = waitingBackendPid,
                        blockerBackendPid = fenceBackendPid,
                    )
                    assertFalse(
                        newerReservation.isCompleted,
                        "the next sequence range must wait for the fence transaction to commit",
                    )

                    releaseFenceTransaction.complete(Unit)
                    withTimeout(5_000) { fenceTransaction.await() }
                    val reservation = withTimeout(5_000) { newerReservation.await() }

                    assertNotNull(reservation)
                    assertEquals(sequenceRange.latestSequence + 1, reservation.firstSequence)
                    assertEquals(sequenceRange.latestSequence, lastProximitySequence(tx, sequenceRange.assignmentId))
                    val newerPoint =
                        ProximityAlertPoint(
                            locationSequence = reservation.firstSequence,
                            geoPoint = GeoPoint(47.4979, 19.0402),
                        )
                    val newerBatch =
                        ProximityAlertBatch(
                            vehicleId = vehicleId,
                            assignmentId = sequenceRange.assignmentId,
                            companyId = 1,
                            latestReservedLocationSequence = reservation.firstSequence,
                            points = listOf(newerPoint),
                        )
                    tx.transactional {
                        repository.claimEntryNotifications(
                            batch = newerBatch,
                            point = newerPoint,
                            candidates = listOf(candidate),
                            attemptedAt = attemptedAt.plusSeconds(1),
                            cooldownCutoff = attemptedAt.minusSeconds(30 * 60),
                        )
                    }
                    val staleClaims =
                        tx.transactional {
                            repository.claimEntryNotifications(
                                batch = batch,
                                point = point,
                                candidates = listOf(ProximityNotificationCandidate(1, staleLocationId)),
                                attemptedAt = attemptedAt,
                                cooldownCutoff = attemptedAt.minusSeconds(30 * 60),
                                sequenceFence = fence,
                            )
                        }
                    assertEquals(
                        ProximityNotificationClaimResult.Stale,
                        staleClaims,
                        "a committed fence must not replay behind an evaluated newer reservation",
                    )
                    assertNull(tx.transactional { repository.find(1, staleLocationId, vehicleId) })
                } finally {
                    releaseFenceTransaction.complete(Unit)
                }
            }
        }
    }

    @Test
    fun `chunk fence progress follows successful savepoint releases only`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (vehicleId, savedLocationId) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Chunk Fence Progress Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Chunk Fence Progress Truck",
                            licensePlate = "PROX-FENCE-PROGRESS",
                        )!!
                    val savedLocation =
                        SavedLocationRepositoryI().create(
                            userId = 1,
                            label = "Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    vehicle.id to savedLocation.id
                }
            val sequenceRange = reserveSequences(tx, vehicleId, pointCount = 2)
            val batch = sequenceRange.batch(vehicleId)
            val firstPoint = sequenceRange.point(0)
            val secondPoint = sequenceRange.point(1)
            val candidate = ProximityNotificationCandidate(1, savedLocationId)
            val invalidCandidate = ProximityNotificationCandidate(Long.MAX_VALUE, savedLocationId)
            val attemptedAt = Instant.parse("2026-01-01T00:00:00Z")

            tx.transactional {
                val sequenceFence = repository.createChunkSequenceFence(batch, batch.points)
                runSuspendCatching {
                    tx.savepoint {
                        repository.claimEntryNotifications(
                            batch = batch,
                            point = firstPoint,
                            candidates = listOf(invalidCandidate),
                            attemptedAt = attemptedAt,
                            cooldownCutoff = attemptedAt.minusSeconds(30 * 60),
                            sequenceFence = sequenceFence,
                        )
                    }
                }.fold(
                    onSuccess = { error("The invalid buyer must fail the initial claim") },
                    onError = { failure -> assertTrue(failure is SQLException) },
                )
                assertEquals(0L, lastProximitySequence(tx, sequenceRange.assignmentId))

                val firstClaim =
                    tx.savepoint {
                        repository.claimEntryNotifications(
                            batch = batch,
                            point = firstPoint,
                            candidates = listOf(candidate),
                            attemptedAt = attemptedAt,
                            cooldownCutoff = attemptedAt.minusSeconds(30 * 60),
                            sequenceFence = sequenceFence,
                        )
                    }
                assertEquals(ProximityNotificationClaimResult.Processed(setOf(savedLocationId)), firstClaim)
                sequenceFence.recordProcessed(firstPoint)

                runSuspendCatching {
                    tx.savepoint {
                        repository.claimEntryNotifications(
                            batch = batch,
                            point = secondPoint,
                            candidates = listOf(invalidCandidate),
                            attemptedAt = attemptedAt.plusSeconds(1),
                            cooldownCutoff = attemptedAt.minusSeconds(30 * 60),
                            sequenceFence = sequenceFence,
                        )
                    }
                }.fold(
                    onSuccess = { error("The invalid buyer must fail the later claim") },
                    onError = { failure -> assertTrue(failure is SQLException) },
                )

                assertTrue(repository.persistChunkSequenceFence(batch, sequenceFence))
            }

            assertEquals(firstPoint.locationSequence, lastProximitySequence(tx, sequenceRange.assignmentId))
            assertNotNull(tx.transactional { repository.find(1, savedLocationId, vehicleId) })
        }
    }

    @Test
    fun `rejected chunk fence persistence rolls back the state transaction`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (vehicleId, savedLocationId) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Chunk Fence Rollback Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Chunk Fence Rollback Truck",
                            licensePlate = "PROX-FENCE-ROLLBACK",
                        )!!
                    val savedLocation =
                        SavedLocationRepositoryI().create(
                            userId = 1,
                            label = "Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    vehicle.id to savedLocation.id
                }
            val sequenceRange = reserveSequences(tx, vehicleId, pointCount = 1)
            val batch = sequenceRange.batch(vehicleId)
            val mismatchedBatch =
                ProximityAlertBatch(
                    vehicleId = batch.vehicleId,
                    assignmentId = batch.assignmentId,
                    companyId = batch.companyId,
                    latestReservedLocationSequence = batch.latestReservedLocationSequence,
                    points = batch.points,
                )
            val point = sequenceRange.point(0)
            val attemptedAt = Instant.parse("2026-01-01T00:00:00Z")

            tx.transactionalWithOutcome {
                val sequenceFence = repository.createChunkSequenceFence(batch, listOf(point))
                val claimResult =
                    tx.savepoint {
                        repository.claimEntryNotifications(
                            batch = batch,
                            point = point,
                            candidates = listOf(ProximityNotificationCandidate(1, savedLocationId)),
                            attemptedAt = attemptedAt,
                            cooldownCutoff = attemptedAt.minusSeconds(30 * 60),
                            sequenceFence = sequenceFence,
                        )
                    }
                assertEquals(
                    ProximityNotificationClaimResult.Processed(setOf(savedLocationId)),
                    claimResult,
                )
                sequenceFence.recordProcessed(point)

                if (repository.persistChunkSequenceFence(mismatchedBatch, sequenceFence)) {
                    TransactionOutcome.Commit(Unit)
                } else {
                    TransactionOutcome.Rollback(Unit)
                }
            }

            assertNull(tx.transactional { repository.find(1, savedLocationId, vehicleId) })
            assertEquals(0L, lastProximitySequence(tx, sequenceRange.assignmentId))
        }
    }

    @Test
    fun `concurrent proximity transitions cannot let an older outside point undo a newer entry`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (vehicleId, savedLocationId) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Concurrent Sequence Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Concurrent Sequence Truck",
                            licensePlate = "PROX-CON-SEQ",
                        )!!
                    val savedLocation =
                        SavedLocationRepositoryI().create(
                            userId = 1,
                            label = "Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    vehicle.id to savedLocation.id
                }
            val sequenceRange = reserveSequences(tx, vehicleId, pointCount = 2)
            val batch = sequenceRange.batch(vehicleId)
            val candidate = ProximityNotificationCandidate(1, savedLocationId)
            val attemptedAt = Instant.parse("2026-01-01T00:00:00Z")

            val currentClaims =
                raceCurrentClaimAndOlderExit(
                    tx = tx,
                    repository = repository,
                    batch = batch,
                    olderPoint = sequenceRange.point(0),
                    currentPoint = sequenceRange.point(1),
                    candidate = candidate,
                    attemptedAt = attemptedAt,
                )

            assertEquals(setOf(savedLocationId), currentClaims)
            val record = tx.transactional { repository.find(1, savedLocationId, vehicleId) }
            assertNotNull(record)
            assertTrue(record.currentlyInside)
            assertEquals(attemptedAt.epochSecond, record.lastAttemptedAt.epochSecond)
            assertEquals(2L, lastProximitySequence(tx, sequenceRange.assignmentId))
        }
    }

    @Test
    fun `concurrent batch claims produce one winner for each candidate`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (vehicleId, candidates) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Concurrent Batch Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Concurrent Batch Truck",
                            licensePlate = "PROX-BATCH-RACE",
                        )!!
                    val firstLocation =
                        SavedLocationRepositoryI().create(1, "Home", 47.4979, 19.0402, 1.0)
                    val secondLocation =
                        SavedLocationRepositoryI().create(2, "Work", 47.5, 19.05, 1.0)
                    vehicle.id to
                        listOf(
                            ProximityNotificationCandidate(1, firstLocation.id),
                            ProximityNotificationCandidate(2, secondLocation.id),
                        )
                }
            val expected = candidates.map(ProximityNotificationCandidate::savedLocationId).toSet()
            val sequenceRange = reserveSequences(tx, vehicleId, pointCount = 1)
            val batch = sequenceRange.batch(vehicleId)
            val attemptedAt = Instant.parse("2026-01-01T00:00:00Z")
            val outcomes =
                raceBatchClaims(
                    tx = tx,
                    repository = repository,
                    batch = batch,
                    point = sequenceRange.point(0),
                    candidates = candidates,
                    attemptedAt = attemptedAt,
                    cooldownCutoff = attemptedAt.minusSeconds(30 * 60),
                )

            assertEquals(1, outcomes.count { it == expected }, "one batch should claim all candidates")
            assertEquals(1, outcomes.count { it.isEmpty() }, "the competing batch must claim none")
        }
    }

    @Test
    fun `batch claim rolls back earlier chunks when a later chunk fails`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (vehicleId, candidates) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Rollback Batch Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Rollback Batch Truck",
                            licensePlate = "PROX-BATCH-ROLLBACK",
                        )!!
                    val savedLocationRepository = SavedLocationRepositoryI()
                    val extraBuyerIds =
                        UsersTable
                            .batchInsert(1..500) { index ->
                                this[UsersTable.email] =
                                    "rollback-buyer-$index-${SecureTokenGenerator.generate(8)}@example.com"
                                this[UsersTable.name] = "Rollback Buyer $index"
                                this[UsersTable.passwordHash] = SecureTokenGenerator.generate(32)
                                this[UsersTable.role] = UserRole.BUYER
                            }.map { it[UsersTable.id].value }
                    val chunkBuyerIds = listOf(1L) + extraBuyerIds.take(499)
                    val locations =
                        // Keep one current 500-candidate chunk valid before the invalid second chunk.
                        chunkBuyerIds.mapIndexed { index, buyerId ->
                            val saved =
                                savedLocationRepository.create(
                                    userId = buyerId,
                                    label = "Rollback $index",
                                    latitude = 47.4979,
                                    longitude = 19.0402,
                                    radiusKm = 1.0,
                                )
                            ProximityNotificationCandidate(buyerId, saved.id)
                        }
                    vehicle.id to locations
                }
            val sequenceRange = reserveSequences(tx, vehicleId, pointCount = 1)
            val batch = sequenceRange.batch(vehicleId)
            val attemptedAt = Instant.parse("2026-01-01T00:00:00Z")
            val invalidCandidate =
                ProximityNotificationCandidate(
                    buyerUserId = Long.MAX_VALUE,
                    savedLocationId = Long.MAX_VALUE,
                )

            assertFails("a foreign-key violation in a later chunk must fail the claim transaction") {
                tx.transactional {
                    repository.claimEntryNotifications(
                        batch = batch,
                        point = sequenceRange.point(0),
                        candidates = candidates + invalidCandidate,
                        attemptedAt = attemptedAt,
                        cooldownCutoff = attemptedAt.minusSeconds(30 * 60),
                    )
                }
            }
            assertNull(
                tx.transactional {
                    repository.find(1, candidates.first().savedLocationId, vehicleId)
                },
                "rows inserted by earlier chunks must roll back with the failed batch",
            )
            assertEquals(0L, lastProximitySequence(tx, sequenceRange.assignmentId))
        }
    }

    @Test
    fun `a proximity record requires its buyer to own the referenced saved location`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (savedLocationId, vehicleId) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Ownership Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Ownership Truck",
                            licensePlate = "PROX-OWNER",
                        )!!
                    val savedLocation =
                        SavedLocationRepositoryI().create(
                            userId = 1,
                            label = "Buyer One Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    savedLocation.id to vehicle.id
                }

            val invalidReferences =
                listOf(
                    Triple(2L, savedLocationId, vehicleId),
                    Triple(Long.MAX_VALUE, savedLocationId, vehicleId),
                    Triple(1L, Long.MAX_VALUE, vehicleId),
                    Triple(1L, savedLocationId, Long.MAX_VALUE),
                )
            invalidReferences.forEach { (buyerUserId, locationId, invalidVehicleId) ->
                val failure =
                    assertFails {
                        tx.transactional {
                            repository.recordEntryAttempted(
                                buyerUserId = buyerUserId,
                                savedLocationId = locationId,
                                vehicleId = invalidVehicleId,
                                attemptedAt = Instant.parse("2026-01-01T00:00:00Z"),
                            )
                        }
                    }

                assertSqlState(failure, "23503")
                assertNull(tx.transactional { repository.find(buyerUserId, locationId, invalidVehicleId) })
            }

            val valid =
                tx.transactional {
                    repository.recordEntryAttempted(
                        buyerUserId = 1,
                        savedLocationId = savedLocationId,
                        vehicleId = vehicleId,
                        attemptedAt = Instant.parse("2026-01-01T00:00:01Z"),
                    )
                }
            assertEquals(1L, valid.buyerUserId)
            assertEquals(savedLocationId, valid.savedLocationId)
        }
    }

    @Test
    fun `deleting a saved location cascades only its proximity state`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val savedLocationRepository = SavedLocationRepositoryI()
            val (deletedLocationId, retainedLocationId, vehicleId) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Cascade Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Cascade Truck",
                            licensePlate = "PROX-CASCADE",
                        )!!
                    val deletedLocation =
                        savedLocationRepository.create(
                            userId = 1,
                            label = "Delete",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    val retainedLocation =
                        savedLocationRepository.create(
                            userId = 1,
                            label = "Retain",
                            latitude = 47.5,
                            longitude = 19.1,
                            radiusKm = 1.0,
                        )
                    val attemptedAt = Instant.parse("2026-01-01T00:00:00Z")
                    repository.recordEntryAttempted(1, deletedLocation.id, vehicle.id, attemptedAt)
                    repository.recordEntryAttempted(1, retainedLocation.id, vehicle.id, attemptedAt)
                    Triple(deletedLocation.id, retainedLocation.id, vehicle.id)
                }

            tx.transactional { savedLocationRepository.delete(deletedLocationId) }

            assertNull(tx.transactional { repository.find(1, deletedLocationId, vehicleId) })
            assertNotNull(tx.transactional { repository.find(1, retainedLocationId, vehicleId) })
        }
    }

    private fun assertSqlState(
        failure: Throwable,
        sqlState: String,
    ) {
        assertTrue(
            generateSequence<Throwable>(failure) { it.cause }
                .filterIsInstance<SQLException>()
                .any { it.sqlState == sqlState },
            "expected PostgreSQL SQLSTATE $sqlState",
        )
    }

    @Suppress("SqlInjection", "CommandInjection") // Fixed PostgreSQL diagnostic query with a bound PID.
    private fun currentPostgresBackendPid(): Int =
        checkNotNull(
            TransactionManager.current().exec(
                stmt = "SELECT pg_backend_pid()",
                explicitStatementType = StatementType.SELECT,
            ) { resultSet ->
                if (resultSet.next()) resultSet.getInt(1) else null
            },
        ) { "PostgreSQL did not return the current backend PID" }

    @Suppress("SqlInjection", "CommandInjection") // Fixed PostgreSQL diagnostic query with bound PIDs.
    private suspend fun awaitPostgresLockWait(
        tx: TransactionalRunner,
        waitingBackendPid: Int,
        blockerBackendPid: Int,
    ) {
        withTimeout(5_000) {
            while (true) {
                val blockedByFence =
                    tx.transactional {
                        TransactionManager.current().exec(
                            stmt = "SELECT ? = ANY(pg_blocking_pids(?))",
                            args =
                                listOf(
                                    IntegerColumnType() to blockerBackendPid,
                                    IntegerColumnType() to waitingBackendPid,
                                ),
                            explicitStatementType = StatementType.SELECT,
                        ) { resultSet ->
                            resultSet.next() && resultSet.getBoolean(1)
                        } == true
                    }
                if (blockedByFence) return@withTimeout
                delay(25)
            }
        }
    }

    private suspend fun raceCurrentClaimAndOlderExit(
        tx: TransactionalRunner,
        repository: ProximityNotificationRepositoryI,
        batch: ProximityAlertBatch,
        olderPoint: ProximityAlertPoint,
        currentPoint: ProximityAlertPoint,
        candidate: ProximityNotificationCandidate,
        attemptedAt: Instant,
    ): Set<Long> =
        coroutineScope {
            val ready = AtomicInteger()
            val start = CompletableDeferred<Unit>()

            suspend fun awaitStart() {
                if (ready.incrementAndGet() == 2) start.complete(Unit)
                withTimeout(5_000) { start.await() }
            }

            val currentClaim =
                async {
                    awaitStart()
                    tx.transactional {
                        repository
                            .claimEntryNotifications(
                                batch = batch,
                                point = currentPoint,
                                candidates = listOf(candidate),
                                attemptedAt = attemptedAt,
                                cooldownCutoff = attemptedAt.minusSeconds(30 * 60),
                            ).claimedLocationIds
                    }
                }
            val olderExit =
                async {
                    awaitStart()
                    tx.transactional {
                        repository.markOutside(
                            batch = batch,
                            point = olderPoint,
                            savedLocationIds = listOf(candidate.savedLocationId),
                        )
                    }
                }

            val claims = currentClaim.await()
            olderExit.await()
            claims
        }

    private suspend fun raceBatchClaims(
        tx: TransactionalRunner,
        repository: ProximityNotificationRepositoryI,
        batch: ProximityAlertBatch,
        point: ProximityAlertPoint,
        candidates: List<ProximityNotificationCandidate>,
        attemptedAt: Instant,
        cooldownCutoff: Instant,
    ): List<Set<Long>> =
        coroutineScope {
            val ready = AtomicInteger()
            val start = CompletableDeferred<Unit>()
            val attempts =
                listOf(candidates, candidates.reversed()).map { candidateBatch ->
                    async {
                        if (ready.incrementAndGet() == 2) start.complete(Unit)
                        withTimeout(5_000) { start.await() }
                        tx.transactional {
                            repository.claimEntryNotifications(
                                batch = batch,
                                point = point,
                                candidates = candidateBatch,
                                attemptedAt = attemptedAt,
                                cooldownCutoff = cooldownCutoff,
                            )
                        }
                    }
                }
            attempts.awaitAll().map(ProximityNotificationClaimResult::claimedLocationIds)
        }

    @Test
    fun `overlapping saved locations enforce per buyer and vehicle cooldown across locations`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = ProximityNotificationRepositoryI()
            val (vehicleId, firstLocationId, secondLocationId) =
                tx.transactional {
                    val company =
                        CompanyRepositoryI().create(
                            name = "Cooldown Overlap Company",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val vehicle =
                        VehicleRepositoryI().create(
                            companyId = company.id,
                            label = "Overlap Truck",
                            licensePlate = "PROX-OVERLAP-1",
                        )!!
                    val first =
                        SavedLocationRepositoryI().create(
                            userId = 1,
                            label = "Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    val second =
                        SavedLocationRepositoryI().create(
                            userId = 1,
                            label = "Work Overlap",
                            latitude = 47.4980,
                            longitude = 19.0403,
                            radiusKm = 1.5,
                        )
                    Triple(vehicle.id, first.id, second.id)
                }
            val sequenceRange = reserveSequences(tx, vehicleId, pointCount = 2)
            val batch = sequenceRange.batch(vehicleId)
            val firstAttemptAt = Instant.parse("2026-01-01T00:00:00Z")
            val firstClaims =
                tx.transactional {
                    repository
                        .claimEntryNotifications(
                            batch = batch,
                            point = sequenceRange.point(0),
                            candidates = listOf(ProximityNotificationCandidate(1, firstLocationId)),
                            attemptedAt = firstAttemptAt,
                            cooldownCutoff = firstAttemptAt.minusSeconds(30 * 60),
                        ).claimedLocationIds
                }
            assertEquals(setOf(firstLocationId), firstClaims)

            val tenMinutesLater = firstAttemptAt.plusSeconds(10 * 60)
            val overlappingClaims =
                tx.transactional {
                    repository
                        .claimEntryNotifications(
                            batch = batch,
                            point = sequenceRange.point(1),
                            candidates = listOf(ProximityNotificationCandidate(1, secondLocationId)),
                            attemptedAt = tenMinutesLater,
                            cooldownCutoff = tenMinutesLater.minusSeconds(30 * 60),
                        ).claimedLocationIds
                }
            assertEquals(emptySet(), overlappingClaims)
        }
    }
}
