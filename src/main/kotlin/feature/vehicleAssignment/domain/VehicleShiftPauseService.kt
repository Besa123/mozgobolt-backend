/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentPauseInterval

/** Mid-shift GPS pause/resume (`magánút`) lifecycle and pause-interval queries. */
interface VehicleShiftPauseService {
    /** Pauses GPS tracking for the vendor's active shift and clears live visibility post-commit. */
    suspend fun pauseActiveAssignment(vendorUserId: Long): AppResult<VehicleAssignment, VehicleAssignmentError>

    /** Resumes GPS tracking for the vendor's currently paused active shift. */
    suspend fun resumeActiveAssignment(vendorUserId: Long): AppResult<VehicleAssignment, VehicleAssignmentError>

    /** Lists pause intervals recorded for [assignmentId]. */
    suspend fun findPauseIntervals(assignmentId: Long): List<VehicleAssignmentPauseInterval> = emptyList()

    /**
     * Deletes raw GPS location history for [assignmentId] when owned by [vendorUserId] and not
     * blocked by an active legal hold, keeping the assignment summary intact.
     */
    suspend fun deleteLocationHistory(
        vendorUserId: Long,
        assignmentId: Long,
    ): AppResult<Unit, VehicleAssignmentError> = AppResult.Error(VehicleAssignmentError.ASSIGNMENT_NOT_FOUND)
}
