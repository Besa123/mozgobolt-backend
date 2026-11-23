/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.routing.dto.request

import com.mozgobolt.core.domain.validation.ValidatedRequest
import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.core.domain.validation.ValidationIssue
import kotlinx.serialization.Serializable

@Serializable
data class LinkVehicleRequestDto(
    val shareLocationWithCustomers: Boolean,
    val expectedCurrentAssignmentId: Long?,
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
        }
}
