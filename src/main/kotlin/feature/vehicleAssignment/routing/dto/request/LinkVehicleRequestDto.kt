/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.routing.dto.request

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import kotlinx.serialization.Serializable

@Serializable
data class LinkVehicleRequestDto(
    val shareLocationWithCustomers: Boolean,
    val expectedCurrentAssignmentId: Long?,
    val driverContactSharingEnabled: Boolean = false,
    val actorCapacity: String = DriverActorCapacity.EMPLOYEE.name,
) : ValidatedRequest {
    override fun validateIssues() =
        buildList {
            if (expectedCurrentAssignmentId != null && expectedCurrentAssignmentId <= 0L) {
                add(
                    ValidationIssue(
                        pointer = "/expectedCurrentAssignmentId",
                        code = ValidationCodes.OUT_OF_RANGE,
                        detail = "Expected current assignment id must be positive or null",
                    ),
                )
            }
            if (DriverActorCapacity.entries.none { it.name == actorCapacity }) {
                val allowed = DriverActorCapacity.entries.joinToString { it.name }
                add(
                    ValidationIssue(
                        pointer = "/actorCapacity",
                        code = ValidationCodes.INVALID_VALUE,
                        detail = "actorCapacity must be one of $allowed",
                    ),
                )
            }
        }
}
