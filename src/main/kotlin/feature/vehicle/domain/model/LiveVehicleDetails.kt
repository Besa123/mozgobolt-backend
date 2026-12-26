/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.domain.model

import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment

data class CompanyVehiclesPage(
    val vehicles: PageResult<Vehicle>,
    val callerRole: CompanyRole,
)

data class LiveVehicleDetails(
    val vehicle: Vehicle,
    val companyName: String,
    val assignment: VehicleAssignment,
)
