/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.domain

import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentPauseInterval
import java.time.Instant

/** Read operations for vehicle assignments and their active-shift state. */
interface VehicleAssignmentQueryRepository {
    /** Returns the database's current UTC time within the caller's active transaction. */
    suspend fun currentDatabaseTime(): Instant

    /** Finds an assignment by its [assignmentId], or `null` if it does not exist. */
    suspend fun findById(assignmentId: Long): VehicleAssignment? = null

    /** Finds the active assignment for a vendor, if one exists. */
    suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment?

    /** Finds the active assignment and associated vehicle details for a vendor. */
    suspend fun findActiveDetailsForVendor(vendorUserId: Long): ActiveVehicleAssignment?

    /** Finds the active assignment for a vehicle, if one exists. */
    suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment?

    /**
     * Finds the active assignments for the requested [vehicleIds], keyed by vehicle ID.
     * Short-circuits an empty collection to an empty map.
     */
    suspend fun findActiveForVehicles(vehicleIds: Collection<Long>): Map<Long, VehicleAssignment> {
        if (vehicleIds.isEmpty()) return emptyMap()
        val result = LinkedHashMap<Long, VehicleAssignment>(vehicleIds.size)
        for (vehicleId in vehicleIds.distinct()) {
            findActiveForVehicle(vehicleId)?.let { assignment -> result[vehicleId] = assignment }
        }
        return result
    }

    /** Lists all assignments associated with a company. */
    suspend fun findAllForCompany(companyId: Long): List<VehicleAssignment>

    /** Lists the complete assignment history owned by a vendor in ascending assignment ID order. */
    suspend fun findAllForVendor(vendorUserId: Long): List<VehicleAssignment>

    /** Lists active assignments associated with vehicles in a company. */
    suspend fun findActiveForCompany(companyId: Long): List<VehicleAssignment> =
        findAllForCompany(companyId).filter { it.isActive }

    /**
     * Returns up to [limit] active assignments whose last telemetry time, or start time if they
     * have never sent telemetry, is before [cutoff]. Persistence implementations must lock the
     * selected rows until the caller's transaction completes so telemetry refreshes serialize with
     * the decision to end them. End returned assignments in that same transaction.
     */
    suspend fun findStaleActiveBefore(
        cutoff: Instant,
        limit: Int,
    ): List<VehicleAssignment>

    /**
     * Lists pause intervals recorded for [assignmentId] in ascending
     * [VehicleAssignmentPauseInterval.pausedAt] order.
     */
    suspend fun findPauseIntervals(assignmentId: Long): List<VehicleAssignmentPauseInterval> = emptyList()
}
