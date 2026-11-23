/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.domain

import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment

/** Narrow assignment operations used by session and account lifecycle features. */
interface VehicleAssignmentSessionTerminator {
    /** Finds a vendor's active assignment, if one exists. */
    suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment?

    /** Ends a vendor's active assignment and returns the ended record, if any. */
    suspend fun endActiveAssignmentForVendor(vendorUserId: Long): VehicleAssignment?

    /** Ends the active assignment only when it was started by [sessionFamilyId]. */
    suspend fun endActiveAssignmentForSession(
        vendorUserId: Long,
        sessionFamilyId: String,
    ): VehicleAssignment? {
        val active = findActiveForVendor(vendorUserId) ?: return null
        if (active.sessionFamilyId != sessionFamilyId) return null
        return endActiveAssignmentForVendor(vendorUserId)
    }

    /** Notifies live-location consumers that the supplied assignments have ended. */
    fun notifyEndedAssignments(assignments: List<VehicleAssignment>)
}
