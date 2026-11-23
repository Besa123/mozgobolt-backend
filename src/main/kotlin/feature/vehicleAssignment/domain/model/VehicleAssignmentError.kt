/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.domain.model

enum class VehicleAssignmentError {
    VEHICLE_NOT_FOUND,
    FORBIDDEN,
    VEHICLE_ALREADY_ASSIGNED,
    VEHICLE_ARCHIVED,
    STALE_ASSIGNMENT,
    SHIFT_OWNED_BY_ANOTHER_SESSION,
    NOT_LINKED,
    NOT_ADMIN,
    NO_ACTIVE_ASSIGNMENT,
}
