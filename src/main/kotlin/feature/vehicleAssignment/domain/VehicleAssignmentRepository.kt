/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.domain

/** Persistence operations for vehicle assignments and their active-shift state. */
interface VehicleAssignmentRepository :
    VehicleAssignmentQueryRepository,
    VehicleAssignmentCommandRepository
