/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.domain.model

data class ActiveVehicleAssignment(
    val id: Long,
    val vehicleId: Long,
    val companyId: Long,
    val vehicleLabel: String,
    val licensePlate: String,
    val sharesLocationWithCustomers: Boolean = false,
    val canSubmitTelemetry: Boolean = true,
)
