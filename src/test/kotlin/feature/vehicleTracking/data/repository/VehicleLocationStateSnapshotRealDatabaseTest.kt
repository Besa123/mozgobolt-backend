/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.repository

import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleTracking.VehicleTrackingTestHarness
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.withRealVehicleTrackingDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class VehicleLocationStateSnapshotRealDatabaseTest {
    @Test
    fun `live-state snapshot chooses the latest recent point from only active consented assignments`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val asOf = harness.databaseNow()
            val staleAfter = Duration.ofMinutes(5)
            val cutoff = asOf.minus(staleAfter)
            val startedAt = asOf.minusSeconds(60 * 60)
            val publicVehicleId = harness.seedVehicle()
            val privateVehicleId = harness.seedVehicle()
            val endedVehicleId = harness.seedVehicle()
            val thirdVendorId =
                harness.tx.transactional {
                    UsersTable
                        .insertAndGetId { row ->
                            row[UsersTable.email] = "snapshot-vendor@example.com"
                            row[UsersTable.name] = "Snapshot Vendor"
                            row[UsersTable.passwordHash] = "unused"
                            row[UsersTable.role] = UserRole.VENDOR
                        }.value
                }
            val publicAssignment =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = publicVehicleId,
                            vendorUserId = 1,
                            startedAt = startedAt,
                            locationSharingConsentedAt = startedAt,
                        )
                    },
                )
            val privateAssignment =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = privateVehicleId,
                            vendorUserId = 2,
                            startedAt = startedAt,
                        )
                    },
                )
            val previouslyEndedAssignment =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = endedVehicleId,
                            vendorUserId = thirdVendorId,
                            startedAt = startedAt,
                        )
                    },
                )
            assertTrue(
                harness.tx.transactional {
                    harness.assignmentRepository.endAssignment(
                        previouslyEndedAssignment.id,
                        asOf.minusSeconds(30),
                    )
                },
            )
            val endedAssignment =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = endedVehicleId,
                            vendorUserId = thirdVendorId,
                            startedAt = asOf.minusSeconds(20),
                            locationSharingConsentedAt = asOf.minusSeconds(20),
                        )
                    },
                )
            assertTrue(
                harness.tx.transactional {
                    harness.assignmentRepository.endAssignment(endedAssignment.id, asOf.minusSeconds(1))
                },
            )

            val latestPublicPoint =
                locationUpdate(
                    publicVehicleId,
                    vendorUserId = 1,
                    assignmentId = publicAssignment.id,
                    recordedAt = asOf.minusSeconds(2),
                )
            harness.tx.transactional {
                harness.locationRepository.insertAllForCurrentReferences(
                    listOf(
                        locationUpdate(
                            publicVehicleId,
                            vendorUserId = 1,
                            assignmentId = publicAssignment.id,
                            recordedAt = cutoff.minusSeconds(1),
                        ),
                        latestPublicPoint,
                        locationUpdate(
                            publicVehicleId,
                            vendorUserId = 1,
                            assignmentId = publicAssignment.id,
                            recordedAt = asOf.plusSeconds(60 * 60),
                        ),
                        locationUpdate(
                            privateVehicleId,
                            vendorUserId = 2,
                            assignmentId = privateAssignment.id,
                            recordedAt = asOf.minusSeconds(1),
                        ),
                        locationUpdate(
                            endedVehicleId,
                            vendorUserId = thirdVendorId,
                            assignmentId = endedAssignment.id,
                            recordedAt = asOf.minusSeconds(1),
                        ),
                    ),
                )
            }

            val snapshot =
                harness.tx.transactionalReadOnlySnapshot {
                    harness.locationRepository.findLiveStateSnapshot(staleAfter)
                }

            assertEquals(
                setOf(publicVehicleId, privateVehicleId),
                snapshot.activeAssignments.map { it.vehicleId }.toSet(),
            )
            assertEquals(
                mapOf(
                    publicVehicleId to publicAssignment.id,
                    privateVehicleId to privateAssignment.id,
                    endedVehicleId to endedAssignment.id,
                ),
                snapshot.latestAssignmentIdsByVehicle,
            )
            assertTrue(
                snapshot.activeAssignments.single { it.vehicleId == publicVehicleId }.sharesLocationWithCustomers,
            )
            assertFalse(
                snapshot.activeAssignments.single { it.vehicleId == privateVehicleId }.sharesLocationWithCustomers,
            )
            assertEquals(listOf(latestPublicPoint), snapshot.latestLocations)
        }
    }

    @Test
    fun `recovery ignores late GPS fixes in both the outbox and persisted history`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val now = harness.databaseNow()
            val maxAge = Duration.ofMinutes(5)
            val startedAt = now.minusSeconds(600)
            val vehicleId = harness.seedVehicle()
            val assignment =
                harness.tx.transactional {
                    checkNotNull(
                        harness.assignmentRepository.startAssignment(
                            vehicleId = vehicleId,
                            vendorUserId = 1,
                            startedAt = startedAt,
                            locationSharingConsentedAt = startedAt,
                        ),
                    )
                }
            val lateFix =
                locationUpdate(
                    vehicleId = vehicleId,
                    vendorUserId = 1,
                    assignmentId = assignment.id,
                    recordedAt = now.minusSeconds(360),
                ).copy(receivedAt = now, locationSequence = 1L)

            harness.tx.transactional {
                harness.historyOutboxRepository.enqueue(listOf(lateFix))
                harness.locationRepository.insertAllForCurrentReferences(listOf(lateFix))
            }

            val snapshot =
                harness.tx.transactionalReadOnlySnapshot {
                    harness.locationRepository.findLiveStateSnapshot(maxAge)
                }

            assertEquals(listOf(vehicleId), snapshot.activeAssignments.map { it.vehicleId })
            assertTrue(snapshot.latestLocations.isEmpty())
        }
    }

    @Test
    fun `live-state snapshot uses server sequence and receipt time instead of device timestamp ordering`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val startedAt = harness.databaseNow().minusSeconds(60)
            val assignment =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = vehicleId,
                            vendorUserId = 1,
                            startedAt = startedAt,
                            locationSharingConsentedAt = startedAt,
                        )
                    },
                )
            val reservation =
                checkNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.reserveTelemetrySequences(
                            assignmentId = assignment.id,
                            vendorUserId = 1,
                            sessionFamilyId = "snapshot-sequence-family",
                            pointCount = 2,
                        )
                    },
                )
            val deviceRecordedAt = reservation.receivedAt.plusSeconds(65)
            val first =
                locationUpdate(
                    vehicleId = vehicleId,
                    vendorUserId = 1,
                    assignmentId = assignment.id,
                    recordedAt = deviceRecordedAt,
                ).copy(
                    locationSequence = reservation.firstSequence,
                    receivedAt = reservation.receivedAt,
                )
            val second =
                locationUpdate(
                    vehicleId = vehicleId,
                    vendorUserId = 1,
                    assignmentId = assignment.id,
                    recordedAt = deviceRecordedAt,
                ).copy(
                    latitude = first.latitude + 0.001,
                    locationSequence = reservation.firstSequence + 1,
                    receivedAt = reservation.receivedAt,
                )
            harness.tx.transactional {
                harness.locationRepository.insertAllForCurrentReferences(listOf(first, second))
            }

            val snapshot =
                harness.tx.transactionalReadOnlySnapshot {
                    harness.locationRepository.findLiveStateSnapshot(
                        staleAfter = Duration.ofMinutes(5),
                    )
                }

            assertEquals(listOf(second), snapshot.latestLocations)
        }
    }

    @Test
    fun `concurrent telemetry batches reserve disjoint location sequence ranges`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val assignment =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = vehicleId,
                            vendorUserId = 1,
                            startedAt = Instant.now().minusSeconds(60),
                        )
                    },
                )
            val readyCount = AtomicInteger()
            val bothReady = CompletableDeferred<Unit>()

            val reservations =
                coroutineScope {
                    (1..2)
                        .map {
                            async(Dispatchers.IO) {
                                if (readyCount.incrementAndGet() == 2) bothReady.complete(Unit)
                                withTimeout(5.seconds) { bothReady.await() }
                                harness.tx.transactional {
                                    harness.assignmentRepository.reserveTelemetrySequences(
                                        assignmentId = assignment.id,
                                        vendorUserId = 1,
                                        sessionFamilyId = "concurrent-sequence-family",
                                        pointCount = 2,
                                    )
                                }
                            }
                        }.map { deferred -> checkNotNull(deferred.await()) }
                }

            val sortedStarts = reservations.map { it.firstSequence }.sorted()
            assertEquals(listOf(1L, 3L), sortedStarts)
            assertEquals(
                4L,
                harness.tx.transactional {
                    VehicleAssignmentsTable
                        .select(VehicleAssignmentsTable.lastLocationSequence)
                        .where { VehicleAssignmentsTable.id eq assignment.id }
                        .single()[VehicleAssignmentsTable.lastLocationSequence]
                },
            )
        }
    }

    @Test
    fun `live-state snapshot keeps assignment and location reads in one PostgreSQL snapshot`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val asOf = harness.databaseNow()
            val startedAt = asOf.minusSeconds(60 * 60)
            val vehicleId = harness.seedVehicle()
            val assignment =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = vehicleId,
                            vendorUserId = 1,
                            startedAt = startedAt,
                            locationSharingConsentedAt = startedAt,
                        )
                    },
                )
            val latestPoint =
                locationUpdate(
                    vehicleId = vehicleId,
                    vendorUserId = 1,
                    assignmentId = assignment.id,
                    recordedAt = asOf.minusSeconds(3),
                )
            harness.tx.transactional {
                harness.locationRepository.insertAllForCurrentReferences(listOf(latestPoint))
            }

            coroutineScope {
                val firstReadCompleted = CompletableDeferred<Unit>()
                val resumeSnapshot = CompletableDeferred<Unit>()
                val snapshotRead =
                    async {
                        harness.tx.transactionalReadOnlySnapshot {
                            val activeAssignmentId =
                                VehicleAssignmentsTable
                                    .select(VehicleAssignmentsTable.id)
                                    .where {
                                        (VehicleAssignmentsTable.vehicleId eq vehicleId) and
                                            VehicleAssignmentsTable.endedAt.isNull()
                                    }.single()[VehicleAssignmentsTable.id]
                                    .value
                            assertEquals(assignment.id, activeAssignmentId)
                            firstReadCompleted.complete(Unit)
                            resumeSnapshot.await()
                            harness.locationRepository.findLiveStateSnapshot(Duration.ofMinutes(5))
                        }
                    }

                try {
                    withTimeout(5.seconds) { firstReadCompleted.await() }
                    assertTrue(
                        harness.tx.transactional {
                            harness.assignmentRepository.endAssignment(assignment.id, asOf.minusSeconds(2))
                        },
                    )
                    resumeSnapshot.complete(Unit)

                    val consistentSnapshot = withTimeout(5.seconds) { snapshotRead.await() }
                    assertEquals(
                        setOf(vehicleId),
                        consistentSnapshot.activeAssignments.map { it.vehicleId }.toSet(),
                    )
                    assertEquals(listOf(latestPoint), consistentSnapshot.latestLocations)

                    val currentSnapshot =
                        harness.tx.transactionalReadOnlySnapshot {
                            harness.locationRepository.findLiveStateSnapshot(Duration.ofMinutes(5))
                        }
                    assertTrue(currentSnapshot.activeAssignments.isEmpty())
                    assertTrue(currentSnapshot.latestLocations.isEmpty())
                } finally {
                    resumeSnapshot.complete(Unit)
                    snapshotRead.cancelAndJoin()
                }
            }
        }
    }

    @Test
    fun `live-state snapshot excludes quarantined vehicles, archived vehicles, and Art 18 restricted drivers`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val asOf = harness.databaseNow()
            val startedAt = asOf.minusSeconds(300)
            val staleAfter = Duration.ofMinutes(5)

            val healthyVehicleId = harness.seedVehicle()
            val quarantinedVehicleId = harness.seedVehicle()
            val archivedVehicleId = harness.seedVehicle()
            val restrictedDriverVehicleId = harness.seedVehicle()

            val restrictedDriverId =
                harness.tx.transactional {
                    UsersTable
                        .insertAndGetId { row ->
                            row[UsersTable.email] = "restricted-snapshot@example.com"
                            row[UsersTable.name] = "Restricted Driver"
                            row[UsersTable.passwordHash] = "unused"
                            row[UsersTable.role] = UserRole.VENDOR
                            row[UsersTable.processingRestrictionState] = ProcessingRestrictionState.RESTRICTED_ACCURACY
                        }.value
                }
            val fourthDriverId =
                harness.tx.transactional {
                    UsersTable
                        .insertAndGetId { row ->
                            row[UsersTable.email] = "archived-snapshot@example.com"
                            row[UsersTable.name] = "Archived Vehicle Driver"
                            row[UsersTable.passwordHash] = "unused"
                            row[UsersTable.role] = UserRole.VENDOR
                        }.value
                }
            val quarantinedDriverId =
                harness.tx.transactional {
                    UsersTable
                        .insertAndGetId { row ->
                            row[UsersTable.email] = "quarantined-snapshot@example.com"
                            row[UsersTable.name] = "Quarantined Vehicle Driver"
                            row[UsersTable.passwordHash] = "unused"
                            row[UsersTable.role] = UserRole.VENDOR
                        }.value
                }

            val healthyAssignment =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = healthyVehicleId,
                            vendorUserId = 1,
                            startedAt = startedAt,
                            locationSharingConsentedAt = startedAt,
                        )
                    },
                )
            val quarantinedAssignment =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = quarantinedVehicleId,
                            vendorUserId = quarantinedDriverId,
                            startedAt = startedAt,
                            locationSharingConsentedAt = startedAt,
                        )
                    },
                )
            val archivedAssignment =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = archivedVehicleId,
                            vendorUserId = fourthDriverId,
                            startedAt = startedAt,
                            locationSharingConsentedAt = startedAt,
                        )
                    },
                )
            val restrictedAssignment =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = restrictedDriverVehicleId,
                            vendorUserId = restrictedDriverId,
                            startedAt = startedAt,
                            locationSharingConsentedAt = startedAt,
                        )
                    },
                )

            val healthyPoint =
                locationUpdate(
                    vehicleId = healthyVehicleId,
                    vendorUserId = 1,
                    assignmentId = healthyAssignment.id,
                    recordedAt = asOf.minusSeconds(2),
                )
            harness.tx.transactional {
                harness.locationRepository.insertAllForCurrentReferences(
                    listOf(
                        healthyPoint,
                        locationUpdate(
                            vehicleId = quarantinedVehicleId,
                            vendorUserId = quarantinedDriverId,
                            assignmentId = quarantinedAssignment.id,
                            recordedAt = asOf.minusSeconds(2),
                        ),
                        locationUpdate(
                            vehicleId = archivedVehicleId,
                            vendorUserId = fourthDriverId,
                            assignmentId = archivedAssignment.id,
                            recordedAt = asOf.minusSeconds(2),
                        ),
                        locationUpdate(
                            vehicleId = restrictedDriverVehicleId,
                            vendorUserId = restrictedDriverId,
                            assignmentId = restrictedAssignment.id,
                            recordedAt = asOf.minusSeconds(2),
                        ),
                    ),
                )
                VehiclesTable.update(where = { VehiclesTable.id eq quarantinedVehicleId }) { row ->
                    row[VehiclesTable.quarantinedAt] = asOf.minusSeconds(1)
                    row[VehiclesTable.quarantineReasonCode] = "DSA_ART16"
                }
                VehiclesTable.update(where = { VehiclesTable.id eq archivedVehicleId }) { row ->
                    row[VehiclesTable.archivedAt] = asOf.minusSeconds(1)
                }
            }

            val snapshot =
                harness.tx.transactionalReadOnlySnapshot {
                    harness.locationRepository.findLiveStateSnapshot(staleAfter)
                }

            assertEquals(listOf(healthyVehicleId), snapshot.activeAssignments.map { it.vehicleId })
            assertEquals(listOf(healthyPoint), snapshot.latestLocations)
        }
    }

    private fun locationUpdate(
        vehicleId: Long,
        vendorUserId: Long,
        assignmentId: Long,
        recordedAt: Instant,
    ) = VehicleLocationUpdate(
        vehicleId = vehicleId,
        vendorUserId = vendorUserId,
        latitude = 47.4979,
        longitude = 19.0402,
        recordedAt = recordedAt,
        cellId = CellId("test-cell"),
        sharesLocationWithCustomers = true,
        assignmentId = assignmentId,
    )

    private suspend fun VehicleTrackingTestHarness.databaseNow(): Instant =
        tx.transactional {
            checkNotNull(
                TransactionManager.current().exec(
                    stmt = """SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')""",
                    explicitStatementType = StatementType.SELECT,
                ) { resultSet ->
                    if (resultSet.next()) Instant.parse(resultSet.getString(1)) else null
                },
            ) { "PostgreSQL did not return its current time" }
        }
}
