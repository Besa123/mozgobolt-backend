/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoBounds
import com.mozgobolt.feature.vehicleTracking.service.H3CellIndexer
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import java.math.BigDecimal

data object VehicleLocationsTable : LongIdTable("vehicle_locations") {
    val vehicleId =
        long("vehicle_id").references(
            VehiclesTable.id,
            onDelete = ReferenceOption.CASCADE,
            onUpdate = ReferenceOption.RESTRICT,
        )

    // Intentionally carries no FK to users so user deletion enqueues O(1) async erasure.
    val vendorUserId = long("vendor_user_id").nullable()

    // Which driving session this point was recorded during — backs VehicleLocationRepositoryI's
    // retention purge, which scopes its 30-day cutoff to a session's ended_at, not each row's own
    // recordedAt.
    val assignmentId = long("assignment_id").nullable()

    val latitude = decimal("latitude", 9, 6)
    val longitude = decimal("longitude", 9, 6)
    val recordedAt = timestamptz("recorded_at")

    val receivedAt = timestamptz("received_at")
    val locationSequence = long("location_sequence").default(0)

    // Persist the ingestion-time H3 cell so a future historical proximity query can index it
    // without recomputing every stored coordinate.
    val cellId = varchar("cell_id", H3CellIndexer.CELL_ADDRESS_MAX_LENGTH)
    val idempotencyKey = varchar("idempotency_key", 36).uniqueIndex()

    init {
        check("vehicle_locations_latitude_range_check") {
            (latitude greaterEq BigDecimal.valueOf(GeoBounds.MIN_LATITUDE)) and
                (latitude lessEq BigDecimal.valueOf(GeoBounds.MAX_LATITUDE))
        }
        check("vehicle_locations_longitude_range_check") {
            (longitude greaterEq BigDecimal.valueOf(GeoBounds.MIN_LONGITUDE)) and
                (longitude lessEq BigDecimal.valueOf(GeoBounds.MAX_LONGITUDE))
        }
        check("vehicle_locations_assignment_vendor_required_check") {
            assignmentId.isNull() or vendorUserId.isNotNull()
        }
        check("vehicle_locations_sequence_nonnegative_check") {
            locationSequence greaterEq 0
        }
        foreignKey(
            assignmentId to VehicleAssignmentsTable.id,
            vehicleId to VehicleAssignmentsTable.vehicleId,
            onDelete = ReferenceOption.CASCADE,
            onUpdate = ReferenceOption.RESTRICT,
        )
        foreignKey(
            assignmentId to VehicleAssignmentsTable.id,
            vendorUserId to VehicleAssignmentsTable.vendorUserId,
            onDelete = ReferenceOption.CASCADE,
            onUpdate = ReferenceOption.RESTRICT,
        )
        index("vehicle_locations_vendor_user_id_idx", false, vendorUserId)
        index(
            "vehicle_locations_assignment_recorded_at_idx",
            false,
            assignmentId,
            recordedAt,
            filterCondition = { assignmentId.isNotNull() },
        )
        index(
            "vehicle_locations_assignment_received_sequence_idx",
            false,
            assignmentId,
            receivedAt,
            locationSequence,
            filterCondition = { assignmentId.isNotNull() },
        )
        index(
            "vehicle_locations_unassigned_recorded_at_idx",
            false,
            recordedAt,
            filterCondition = { assignmentId.isNull() },
        )
        uniqueIndex(
            assignmentId,
            locationSequence,
            filterCondition = { assignmentId.isNotNull() and (locationSequence greater 0L) },
        )
    }
}
