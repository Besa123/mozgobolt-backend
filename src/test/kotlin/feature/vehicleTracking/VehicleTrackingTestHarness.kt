/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking

import com.mozgobolt.core.database.InstantTimestamptzColumnType
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.withRealDatabaseDataSource
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationHistoryOutboxTable
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationsTable
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationHistoryOutboxRepositoryI
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationRepositoryI
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

data class VehicleTrackingTestHarness(
    val locationRepository: VehicleLocationRepositoryI,
    val historyOutboxRepository: VehicleLocationHistoryOutboxRepositoryI,
    val assignmentRepository: VehicleAssignmentRepositoryI,
    val tx: TransactionalRunner,
    val dataSource: DataSource,
) {
    /** A vehicle in a fresh company — the shared starting point every test in this harness needs. */
    suspend fun seedVehicle(): Long =
        tx.transactional {
            val company =
                CompanyRepositoryI().create(
                    name = "Retention Test Co",
                    inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                )
            VehicleRepositoryI()
                .create(companyId = company.id, label = "Retention Truck", licensePlate = "RETAIN-1")!!
                .id
        }

    /** Starts and immediately ends an assignment for [vehicleId], backdated so its `endedAt` is
     * exactly [endedAt] — lets a test control the retention cutoff precisely, rather than relying
     * on real wall-clock elapsed time. Uses vendor user id 1, one of [withRealDatabase]'s two
     * seeded users. */
    suspend fun seedEndedAssignment(
        vehicleId: Long,
        endedAt: Instant,
        vendorUserId: Long = 1,
    ): Long =
        tx.transactional {
            val assignment = assignmentRepository.startAssignment(vehicleId, vendorUserId, endedAt)!!
            assignmentRepository.endAssignment(assignment.id, endedAt)
            assignment.id
        }

    /** A still-active assignment (never ended) — must never be affected by the retention purge,
     * regardless of how old its points are. */
    suspend fun seedActiveAssignment(
        vehicleId: Long,
        startedAt: Instant,
        vendorUserId: Long = 1,
    ): Long =
        tx.transactional {
            assignmentRepository.startAssignment(vehicleId, vendorUserId, startedAt)!!.id
        }

    suspend fun ensurePartitionFor(receivedAt: Instant) {
        tx.transactional {
            TransactionManager.current().exec(
                stmt = "SELECT ensure_vehicle_locations_partition_for(?)",
                args = listOf(InstantTimestamptzColumnType() to receivedAt),
                explicitStatementType = StatementType.SELECT,
            ) { resultSet ->
                resultSet.next()
            }
        }
    }

    suspend fun seedLocation(
        vehicleId: Long,
        assignmentId: Long?,
        recordedAt: Instant,
    ) {
        ensurePartitionFor(recordedAt)
        tx.transactional {
            locationRepository.insertAll(
                listOf(
                    VehicleLocationUpdate(
                        vehicleId = vehicleId,
                        vendorUserId = 1,
                        latitude = 47.4979,
                        longitude = 19.0402,
                        recordedAt = recordedAt,
                        cellId = CellId("irrelevant"),
                        assignmentId = assignmentId,
                    ),
                ),
            )
        }
    }

    suspend fun seedHistoryOutboxPoints(
        vehicleId: Long,
        assignmentId: Long,
        recordedAt: Instant,
        pointCount: Int = 1,
    ) {
        val updates =
            (1..pointCount).map { sequence ->
                VehicleLocationUpdate(
                    vehicleId = vehicleId,
                    vendorUserId = 1,
                    latitude = 47.4979,
                    longitude = 19.0402,
                    recordedAt = recordedAt,
                    receivedAt = recordedAt,
                    cellId = CellId("irrelevant"),
                    assignmentId = assignmentId,
                    idempotencyKey = UUID.randomUUID(),
                    locationSequence = sequence.toLong(),
                )
            }

        tx.transactional { historyOutboxRepository.enqueue(updates) }
    }

    suspend fun countLocationsForAssignment(assignmentId: Long?): Int =
        tx.transactional {
            VehicleLocationsTable
                .selectAll()
                .count { it[VehicleLocationsTable.assignmentId] == assignmentId }
        }

    suspend fun countHistoryOutboxPointsForAssignment(assignmentId: Long): Int =
        tx.transactional {
            VehicleLocationHistoryOutboxTable
                .selectAll()
                .count { it[VehicleLocationHistoryOutboxTable.assignmentId] == assignmentId }
        }

    suspend fun countLocations(): Long = tx.transactional { VehicleLocationsTable.selectAll().count() }
}

fun withRealVehicleTrackingDatabase(block: suspend (VehicleTrackingTestHarness) -> Unit) {
    withRealDatabaseDataSource { _, tx, dataSource ->
        block(
            VehicleTrackingTestHarness(
                locationRepository = VehicleLocationRepositoryI(),
                historyOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                assignmentRepository = VehicleAssignmentRepositoryI(),
                tx = tx,
                dataSource = dataSource,
            ),
        )
    }
}
