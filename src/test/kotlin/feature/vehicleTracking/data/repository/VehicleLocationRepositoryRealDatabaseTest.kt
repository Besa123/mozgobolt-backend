/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.repository

import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationHistoryOutboxTable
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationsTable
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoBounds
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.withRealVehicleTrackingDatabase
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class VehicleLocationRepositoryRealDatabaseTest {
    @Test
    fun `both legal coordinate extremes persist exactly in a batch`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val updates =
                listOf(
                    locationUpdate(
                        vehicleId = vehicleId,
                        latitude = GeoBounds.MIN_LATITUDE,
                        longitude = GeoBounds.MIN_LONGITUDE,
                        recordedAt = Instant.parse("2026-01-01T00:00:00Z"),
                    ),
                    locationUpdate(
                        vehicleId = vehicleId,
                        latitude = GeoBounds.MAX_LATITUDE,
                        longitude = GeoBounds.MAX_LONGITUDE,
                        recordedAt = Instant.parse("2026-01-01T00:00:01Z"),
                    ),
                )

            harness.ensurePartitionFor(Instant.parse("2026-01-01T00:00:00Z"))
            harness.tx.transactional { harness.locationRepository.insertAll(updates) }

            val persistedCoordinates =
                harness.tx.transactional {
                    VehicleLocationsTable
                        .selectAll()
                        .orderBy(VehicleLocationsTable.id to SortOrder.ASC)
                        .map { row ->
                            row[VehicleLocationsTable.latitude].toDouble() to
                                row[VehicleLocationsTable.longitude].toDouble()
                        }
                }
            assertEquals(
                listOf(
                    GeoBounds.MIN_LATITUDE to GeoBounds.MIN_LONGITUDE,
                    GeoBounds.MAX_LATITUDE to GeoBounds.MAX_LONGITUDE,
                ),
                persistedCoordinates,
            )
        }
    }

    @Test
    fun `out-of-range coordinates reject the whole batch`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val valid =
                locationUpdate(
                    vehicleId = vehicleId,
                    recordedAt = Instant.parse("2026-01-01T00:00:00Z"),
                )
            val invalidCoordinates =
                listOf(
                    locationUpdate(
                        vehicleId = vehicleId,
                        latitude = 90.000001,
                        recordedAt = Instant.parse("2026-01-01T00:00:01Z"),
                    ),
                    locationUpdate(
                        vehicleId = vehicleId,
                        latitude = -90.000001,
                        recordedAt = Instant.parse("2026-01-01T00:00:02Z"),
                    ),
                    locationUpdate(
                        vehicleId = vehicleId,
                        longitude = 180.000001,
                        recordedAt = Instant.parse("2026-01-01T00:00:03Z"),
                    ),
                    locationUpdate(
                        vehicleId = vehicleId,
                        longitude = -180.000001,
                        recordedAt = Instant.parse("2026-01-01T00:00:04Z"),
                    ),
                )

            harness.ensurePartitionFor(valid.receivedAt)
            invalidCoordinates.forEach { invalid ->
                val failure =
                    assertFails {
                        harness.tx.transactional {
                            harness.locationRepository.insertAll(listOf(valid, invalid))
                        }
                    }

                assertSqlState(failure, "23514")
                assertEquals(0L, harness.countLocations(), "a failed batch must not leave its valid row behind")
            }
        }
    }

    @Test
    fun `a missing vehicle foreign key rolls back the batch and missing assignment references are skipped`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val assignmentId =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = vehicleId,
                            vendorUserId = 1,
                            startedAt = Instant.parse("2026-01-01T00:00:00Z"),
                        )
                    },
                ).id
            val valid = locationUpdate(vehicleId, recordedAt = Instant.parse("2026-01-01T00:00:00Z"))
            val missingVehicle =
                locationUpdate(
                    vehicleId = Long.MAX_VALUE,
                    recordedAt = Instant.parse("2026-01-01T00:00:01Z"),
                )
            val staleReferences =
                listOf(
                    locationUpdate(
                        vehicleId = vehicleId,
                        assignmentId = Long.MAX_VALUE,
                        recordedAt = Instant.parse("2026-01-01T00:00:02Z"),
                    ),
                    locationUpdate(
                        vehicleId = vehicleId,
                        assignmentId = assignmentId,
                        vendorUserId = Long.MAX_VALUE,
                        recordedAt = Instant.parse("2026-01-01T00:00:03Z"),
                    ),
                )

            harness.ensurePartitionFor(valid.receivedAt)
            val failure =
                assertFails {
                    harness.tx.transactional {
                        harness.locationRepository.insertAll(listOf(valid, missingVehicle))
                    }
                }
            assertSqlState(failure, "23503")
            assertEquals(0L, harness.countLocations())

            val skipped =
                harness.tx.transactional {
                    harness.locationRepository.insertAllForCurrentReferences(staleReferences)
                }
            assertEquals(staleReferences.size, skipped)
            assertEquals(0L, harness.countLocations())
        }
    }

    @Test
    fun `assignment identity must match both the telemetry vehicle and vendor`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleRepository = VehicleRepositoryI()
            val vehicleId = harness.seedVehicle()
            val companyId = requireNotNull(harness.tx.transactional { vehicleRepository.findById(vehicleId) }).companyId
            val otherVehicleId =
                requireNotNull(
                    harness.tx.transactional {
                        vehicleRepository.create(companyId, "Other truck", "OTHER-LOCATION-PLATE")
                    },
                ).id
            val assignmentId =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = vehicleId,
                            vendorUserId = 1,
                            startedAt = Instant.parse("2026-01-01T00:00:00Z"),
                        )
                    },
                ).id
            val inconsistentUpdates =
                listOf(
                    locationUpdate(
                        vehicleId = otherVehicleId,
                        vendorUserId = 1,
                        assignmentId = assignmentId,
                        recordedAt = Instant.parse("2026-01-01T00:00:01Z"),
                    ),
                    locationUpdate(
                        vehicleId = vehicleId,
                        vendorUserId = 2,
                        assignmentId = assignmentId,
                        recordedAt = Instant.parse("2026-01-01T00:00:02Z"),
                    ),
                )

            harness.ensurePartitionFor(Instant.parse("2026-01-01T00:00:00Z"))
            val skipped =
                harness.tx.transactional {
                    harness.locationRepository.insertAllForCurrentReferences(inconsistentUpdates)
                }

            assertEquals(inconsistentUpdates.size, skipped)
            assertEquals(0L, harness.countLocations())
        }
    }

    @Test
    fun `an assigned location cannot omit the vendor required by its assignment`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val assignmentId =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = vehicleId,
                            vendorUserId = 1,
                            startedAt = Instant.parse("2026-01-01T00:00:00Z"),
                        )
                    },
                ).id

            harness.ensurePartitionFor(Instant.parse("2026-01-01T00:00:01Z"))
            val failure =
                assertFails {
                    harness.tx.transactional {
                        VehicleLocationsTable.insert {
                            it[VehicleLocationsTable.vehicleId] = vehicleId
                            it[VehicleLocationsTable.vendorUserId] = null
                            it[VehicleLocationsTable.assignmentId] = assignmentId
                            it[VehicleLocationsTable.latitude] = BigDecimal("47.497900")
                            it[VehicleLocationsTable.longitude] = BigDecimal("19.040200")
                            it[VehicleLocationsTable.recordedAt] = Instant.parse("2026-01-01T00:00:01Z")
                            it[VehicleLocationsTable.receivedAt] = Instant.parse("2026-01-01T00:00:01Z")
                            it[VehicleLocationsTable.cellId] = "test-cell"
                            it[VehicleLocationsTable.idempotencyKey] = UUID.randomUUID().toString()
                        }
                    }
                }

            assertSqlState(failure, "23514")
            assertEquals(0L, harness.countLocations())
        }
    }

    @Test
    fun `deleting an assignment does not synchronously cascade vehicle_locations`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val assignmentId =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = vehicleId,
                            vendorUserId = 1,
                            startedAt = Instant.parse("2026-01-01T00:00:00Z"),
                        )
                    },
                ).id
            harness.ensurePartitionFor(Instant.parse("2026-01-01T00:00:01Z"))
            harness.tx.transactional {
                harness.locationRepository.insertAll(
                    listOf(
                        locationUpdate(
                            vehicleId = vehicleId,
                            assignmentId = assignmentId,
                            recordedAt = Instant.parse("2026-01-01T00:00:01Z"),
                        ),
                        locationUpdate(
                            vehicleId = vehicleId,
                            recordedAt = Instant.parse("2026-01-01T00:00:02Z"),
                        ),
                    ),
                )
            }

            assertEquals(
                1,
                harness.tx.transactional {
                    VehicleAssignmentsTable.deleteWhere { VehicleAssignmentsTable.id eq assignmentId }
                },
            )

            assertEquals(1, harness.countLocationsForAssignment(assignmentId))
            assertEquals(1, harness.countLocationsForAssignment(null))
        }
    }

    @Test
    fun `background persistence after assignment deletion skips orphaned location`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val vehicleId = harness.seedVehicle()
            val assignmentId =
                requireNotNull(
                    harness.tx.transactional {
                        harness.assignmentRepository.startAssignment(
                            vehicleId = vehicleId,
                            vendorUserId = 1,
                            startedAt = Instant.parse("2026-01-01T00:00:00Z"),
                        )
                    },
                ).id

            harness.ensurePartitionFor(Instant.parse("2026-01-01T00:00:01Z"))
            assertEquals(
                1,
                harness.tx.transactional {
                    VehicleAssignmentsTable.deleteWhere { VehicleAssignmentsTable.id eq assignmentId }
                },
            )

            val skipped =
                harness.tx.transactional {
                    harness.locationRepository.insertAllForCurrentReferences(
                        listOf(
                            locationUpdate(
                                vehicleId = vehicleId,
                                assignmentId = assignmentId,
                                recordedAt = Instant.parse("2026-01-01T00:00:01Z"),
                            ),
                        ),
                    )
                }

            assertEquals(1, skipped)
            assertEquals(0L, harness.countLocations())
        }
    }

    @Test
    fun `findLatestForAssignment merges newer vehicle_location_history_outbox rows including failed ones`() {
        skipIfNoDocker()

        withRealVehicleTrackingDatabase { harness ->
            val now = Instant.now()
            val vehicleId = harness.seedVehicle()
            val assignmentId = harness.seedActiveAssignment(vehicleId = vehicleId, startedAt = now.minusSeconds(300))
            val persistedRecordedAt = now.minusSeconds(120)
            val outboxRecordedAt = now.minusSeconds(10)

            harness.ensurePartitionFor(persistedRecordedAt)
            harness.tx.transactional {
                harness.locationRepository.insertAll(
                    listOf(
                        locationUpdate(
                            vehicleId = vehicleId,
                            latitude = 47.4979,
                            longitude = 19.0402,
                            recordedAt = persistedRecordedAt,
                            assignmentId = assignmentId,
                        ).copy(receivedAt = persistedRecordedAt, locationSequence = 1L),
                    ),
                )
                harness.historyOutboxRepository.enqueue(
                    listOf(
                        locationUpdate(
                            vehicleId = vehicleId,
                            latitude = 46.2530,
                            longitude = 20.1414,
                            recordedAt = outboxRecordedAt,
                            assignmentId = assignmentId,
                        ).copy(receivedAt = outboxRecordedAt, locationSequence = 2L),
                    ),
                )
                VehicleLocationHistoryOutboxTable.update(
                    where = { VehicleLocationHistoryOutboxTable.assignmentId eq assignmentId },
                ) {
                    it[failedAt] = now.minusSeconds(5)
                    it[lastFailureType] = "STALLED_OUTBOX_TEST"
                }
            }

            val latest =
                assertNotNull(
                    harness.tx.transactional {
                        harness.locationRepository.findLatestForAssignment(assignmentId)
                    },
                )
            assertEquals(2L, latest.locationSequence)
            assertEquals(46.2530, latest.latitude)
            assertEquals(20.1414, latest.longitude)

            // Equal recordedAt tie-breaks by higher locationSequence across persisted and outbox tables.
            val tieRecordedAt = now.minusSeconds(5)
            harness.ensurePartitionFor(tieRecordedAt)
            harness.tx.transactional {
                harness.locationRepository.insertAll(
                    listOf(
                        locationUpdate(
                            vehicleId = vehicleId,
                            latitude = 47.4979,
                            longitude = 19.0402,
                            recordedAt = tieRecordedAt,
                            assignmentId = assignmentId,
                        ).copy(receivedAt = tieRecordedAt, locationSequence = 3L),
                    ),
                )
                harness.historyOutboxRepository.enqueue(
                    listOf(
                        locationUpdate(
                            vehicleId = vehicleId,
                            latitude = 47.5316,
                            longitude = 21.6273,
                            recordedAt = tieRecordedAt,
                            assignmentId = assignmentId,
                        ).copy(receivedAt = tieRecordedAt, locationSequence = 4L),
                    ),
                )
            }

            val tieWinner =
                assertNotNull(
                    harness.tx.transactional {
                        harness.locationRepository.findLatestForAssignment(assignmentId)
                    },
                )
            assertEquals(4L, tieWinner.locationSequence)
            assertEquals(47.5316, tieWinner.latitude)
            assertEquals(21.6273, tieWinner.longitude)
        }
    }

    private fun locationUpdate(
        vehicleId: Long,
        vendorUserId: Long = 1,
        latitude: Double = 47.4979,
        longitude: Double = 19.0402,
        recordedAt: Instant,
        assignmentId: Long? = null,
    ) = VehicleLocationUpdate(
        vehicleId = vehicleId,
        vendorUserId = vendorUserId,
        latitude = latitude,
        longitude = longitude,
        recordedAt = recordedAt,
        cellId = CellId("test-cell"),
        assignmentId = assignmentId,
    )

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
}
