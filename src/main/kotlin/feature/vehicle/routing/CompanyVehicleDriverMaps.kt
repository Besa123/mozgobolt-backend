/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing

import com.mozgobolt.feature.user.domain.model.DriverContactInfo
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment

internal data class CompanyVehicleDriverMaps(
    val activeAssignmentsByVehicleId: Map<Long, VehicleAssignment>,
    val contactsByUserId: Map<Long, DriverContactInfo>,
)
