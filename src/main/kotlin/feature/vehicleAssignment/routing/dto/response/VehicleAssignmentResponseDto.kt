/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.routing.dto.response

import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import kotlinx.serialization.Serializable

@Serializable
data class VehicleAssignmentResponseDto(
    val id: Long,
    val vehicleId: Long,
    val vendorUserId: Long,
    val sharesLocationWithCustomers: Boolean = false,
    val trackingPaused: Boolean = false,
    val trackingPausedAt: String? = null,
    val actorCapacity: String = DriverActorCapacity.EMPLOYEE.name,
    val driverContactSharingEnabled: Boolean = false,
)

fun VehicleAssignment.toResponseDto() =
    VehicleAssignmentResponseDto(
        id = id,
        vehicleId = vehicleId,
        vendorUserId = vendorUserId,
        sharesLocationWithCustomers = sharesLocationWithCustomers,
        trackingPaused = trackingPaused,
        trackingPausedAt = trackingPausedAt?.toString(),
        actorCapacity = actorCapacity.name,
        driverContactSharingEnabled = driverContactSharingEnabled,
    )

@Serializable
data class ActiveVehicleAssignmentResponseDto(
    val id: Long,
    val vehicleId: Long,
    val companyId: Long,
    val vehicleLabel: String,
    val licensePlate: String,
    val sharesLocationWithCustomers: Boolean = false,
    val canSubmitTelemetry: Boolean,
    val trackingPaused: Boolean = false,
    val trackingPausedAt: String? = null,
)

@Serializable
data class CurrentVendorAssignmentResponseDto(
    val activeAssignment: ActiveVehicleAssignmentResponseDto?,
)

fun ActiveVehicleAssignment.toResponseDto() =
    ActiveVehicleAssignmentResponseDto(
        id = id,
        vehicleId = vehicleId,
        companyId = companyId,
        vehicleLabel = vehicleLabel,
        licensePlate = licensePlate,
        sharesLocationWithCustomers = sharesLocationWithCustomers,
        canSubmitTelemetry = canSubmitTelemetry,
        trackingPaused = trackingPaused,
        trackingPausedAt = trackingPausedAt?.toString(),
    )
