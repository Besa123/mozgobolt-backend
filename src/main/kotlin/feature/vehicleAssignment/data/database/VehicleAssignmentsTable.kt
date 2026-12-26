/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentConstraints
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.dao.LongEntity
import org.jetbrains.exposed.v1.dao.LongEntityClass

data object VehicleAssignmentsTable : LongIdTable("vehicle_assignments") {
    val vehicleId =
        long("vehicle_id")
            .references(
                VehiclesTable.id,
                onDelete = ReferenceOption.CASCADE,
                onUpdate = ReferenceOption.RESTRICT,
            ).index()
    val vendorUserId =
        long("vendor_user_id")
            .references(
                UsersTable.id,
                onDelete = ReferenceOption.CASCADE,
                onUpdate = ReferenceOption.RESTRICT,
            ).index()
    val startedAt = timestamptz("started_at")
    val sessionFamilyId =
        varchar("session_family_id", VehicleAssignmentConstraints.SESSION_FAMILY_ID_MAX_LENGTH)
            .nullable()
    val endedAt = timestamptz("ended_at").nullable()
    val locationSharingConsentedAt = timestamptz("location_sharing_consented_at").nullable()
    val lastTelemetryAt = timestamptz("last_telemetry_at").nullable()
    val lastLocationSequence = long("last_location_sequence").default(0)
    val lastProximitySequence = long("last_proximity_sequence").default(0)
    val trackingPaused = bool("tracking_paused").default(false)
    val trackingPausedAt = timestamptz("tracking_paused_at").nullable()
    val actorCapacity =
        enumerationByName<DriverActorCapacity>(
            "actor_capacity",
            VehicleAssignmentConstraints.ACTOR_CAPACITY_COLUMN_LENGTH,
        ).default(DriverActorCapacity.EMPLOYEE)
    val driverContactSharingEnabled = bool("driver_contact_sharing_enabled").default(false)
    val shiftDurationSeconds = long("shift_duration_seconds").nullable()
    val shiftDistanceMeters = double("shift_distance_meters").nullable()

    init {
        uniqueIndex(id, vehicleId)
        uniqueIndex(id, vendorUserId)
        uniqueIndex(
            vendorUserId,
            filterCondition = { endedAt.isNull() },
        )
        uniqueIndex(
            vehicleId,
            filterCondition = { endedAt.isNull() },
        )
        index(
            null,
            false,
            endedAt,
            filterCondition = { endedAt.isNotNull() },
        )
        check("vehicle_assignments_last_location_sequence_nonnegative_check") {
            lastLocationSequence greaterEq 0L
        }
        check("vehicle_assignments_proximity_sequence_range_check") {
            (lastProximitySequence greaterEq 0L) and
                (lastLocationSequence greaterEq lastProximitySequence)
        }
        check("vehicle_assignments_actor_capacity_check") {
            actorCapacity inList DriverActorCapacity.entries
        }
    }
}

class VehicleAssignmentEntity(
    id: EntityID<Long>,
) : LongEntity(id) {
    var vehicleId by VehicleAssignmentsTable.vehicleId
    var vendorUserId by VehicleAssignmentsTable.vendorUserId
    var startedAt by VehicleAssignmentsTable.startedAt
    var sessionFamilyId by VehicleAssignmentsTable.sessionFamilyId
    var endedAt by VehicleAssignmentsTable.endedAt
    var locationSharingConsentedAt by VehicleAssignmentsTable.locationSharingConsentedAt
    var lastTelemetryAt by VehicleAssignmentsTable.lastTelemetryAt
    var lastLocationSequence by VehicleAssignmentsTable.lastLocationSequence
    var lastProximitySequence by VehicleAssignmentsTable.lastProximitySequence
    var trackingPaused by VehicleAssignmentsTable.trackingPaused
    var trackingPausedAt by VehicleAssignmentsTable.trackingPausedAt
    var actorCapacity by VehicleAssignmentsTable.actorCapacity
    var driverContactSharingEnabled by VehicleAssignmentsTable.driverContactSharingEnabled
    var shiftDurationSeconds by VehicleAssignmentsTable.shiftDurationSeconds
    var shiftDistanceMeters by VehicleAssignmentsTable.shiftDistanceMeters

    companion object : LongEntityClass<VehicleAssignmentEntity>(VehicleAssignmentsTable)
}
