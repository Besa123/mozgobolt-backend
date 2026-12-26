/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.data.mapper

import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentEntity
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentPauseIntervalsTable
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentPauseInterval
import org.jetbrains.exposed.v1.core.ResultRow

fun VehicleAssignmentEntity.toVehicleAssignment() =
    VehicleAssignment(
        id = id.value,
        vehicleId = vehicleId,
        vendorUserId = vendorUserId,
        startedAt = startedAt,
        sessionFamilyId = sessionFamilyId,
        endedAt = endedAt,
        locationSharingConsentedAt = locationSharingConsentedAt,
        lastTelemetryAt = lastTelemetryAt,
        trackingPaused = trackingPaused,
        trackingPausedAt = trackingPausedAt,
        actorCapacity = actorCapacity,
        driverContactSharingEnabled = driverContactSharingEnabled,
        shiftDurationSeconds = shiftDurationSeconds,
        shiftDistanceMeters = shiftDistanceMeters,
    )

fun ResultRow.toVehicleAssignment() =
    VehicleAssignment(
        id = this[VehicleAssignmentsTable.id].value,
        vehicleId = this[VehicleAssignmentsTable.vehicleId],
        vendorUserId = this[VehicleAssignmentsTable.vendorUserId],
        startedAt = this[VehicleAssignmentsTable.startedAt],
        sessionFamilyId = this[VehicleAssignmentsTable.sessionFamilyId],
        endedAt = this[VehicleAssignmentsTable.endedAt],
        locationSharingConsentedAt = this[VehicleAssignmentsTable.locationSharingConsentedAt],
        lastTelemetryAt = this[VehicleAssignmentsTable.lastTelemetryAt],
        trackingPaused = this[VehicleAssignmentsTable.trackingPaused],
        trackingPausedAt = this[VehicleAssignmentsTable.trackingPausedAt],
        actorCapacity = this[VehicleAssignmentsTable.actorCapacity],
        driverContactSharingEnabled = this[VehicleAssignmentsTable.driverContactSharingEnabled],
        shiftDurationSeconds = this[VehicleAssignmentsTable.shiftDurationSeconds],
        shiftDistanceMeters = this[VehicleAssignmentsTable.shiftDistanceMeters],
    )

fun ResultRow.toVehicleAssignmentPauseInterval() =
    VehicleAssignmentPauseInterval(
        id = this[VehicleAssignmentPauseIntervalsTable.id].value,
        assignmentId = this[VehicleAssignmentPauseIntervalsTable.assignmentId],
        companyId = this[VehicleAssignmentPauseIntervalsTable.companyId],
        pausedAt = this[VehicleAssignmentPauseIntervalsTable.pausedAt],
        resumedAt = this[VehicleAssignmentPauseIntervalsTable.resumedAt],
    )
