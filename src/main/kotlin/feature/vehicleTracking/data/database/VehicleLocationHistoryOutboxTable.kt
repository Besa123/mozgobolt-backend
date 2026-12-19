/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoBounds
import com.mozgobolt.feature.vehicleTracking.service.H3CellIndexer
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import java.math.BigDecimal

data object VehicleLocationHistoryOutboxTable : LongIdTable("vehicle_location_history_outbox") {
    val vehicleId = long("vehicle_id")
    val vendorUserId = long("vendor_user_id")
    val assignmentId = long("assignment_id")
    val latitude = decimal("latitude", 9, 6)
    val longitude = decimal("longitude", 9, 6)
    val recordedAt = timestamptz("recorded_at")
    val receivedAt = timestamptz("received_at")
    val locationSequence = long("location_sequence")
    val cellId = varchar("cell_id", H3CellIndexer.CELL_ADDRESS_MAX_LENGTH)
    val idempotencyKey = varchar("idempotency_key", 36)
    val createdAt = timestamptz("created_at")
    val correlationId = varchar("correlation_id", 36).nullable()
    val attemptCount = integer("attempt_count").default(0)
    val nextAttemptAt = timestamptz("next_attempt_at")
    val failedAt = timestamptz("failed_at").nullable()
    val lastFailureType = varchar("last_failure_type", 100).nullable()

    init {
        check("vehicle_location_history_outbox_latitude_range_check") {
            (latitude greaterEq BigDecimal.valueOf(GeoBounds.MIN_LATITUDE)) and
                (latitude lessEq BigDecimal.valueOf(GeoBounds.MAX_LATITUDE))
        }
        check("vehicle_location_history_outbox_longitude_range_check") {
            (longitude greaterEq BigDecimal.valueOf(GeoBounds.MIN_LONGITUDE)) and
                (longitude lessEq BigDecimal.valueOf(GeoBounds.MAX_LONGITUDE))
        }
        check("vehicle_location_history_outbox_sequence_positive_check") {
            locationSequence greater 0
        }
        check("vehicle_location_history_outbox_attempt_count_nonnegative_check") {
            attemptCount greaterEq 0
        }
        foreignKey(
            vehicleId to VehiclesTable.id,
            onDelete = ReferenceOption.CASCADE,
            onUpdate = ReferenceOption.RESTRICT,
        )
        foreignKey(
            vendorUserId to UsersTable.id,
            onDelete = ReferenceOption.CASCADE,
            onUpdate = ReferenceOption.RESTRICT,
        )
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
        uniqueIndex(idempotencyKey)
        uniqueIndex(assignmentId, locationSequence)
        index(
            "vehicle_location_history_outbox_due_id_idx",
            false,
            nextAttemptAt,
            id,
            filterCondition = { failedAt.isNull() },
        )
    }
}
