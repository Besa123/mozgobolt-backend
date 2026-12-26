/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.TelemetrySequenceReservation
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import java.time.Instant

/** Batch lookup contract for active vehicle assignments across a page of vehicles. */
interface VehicleAssignmentBatchQueryService {
    /** Returns the active assignment for a vehicle, if one exists. */
    suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment?

    /** Returns active assignments for the requested [vehicleIds], keyed by vehicle ID. */
    suspend fun findActiveForVehicles(vehicleIds: Collection<Long>): Map<Long, VehicleAssignment> {
        if (vehicleIds.isEmpty()) return emptyMap()
        val result = LinkedHashMap<Long, VehicleAssignment>(vehicleIds.size)
        for (vehicleId in vehicleIds.distinct()) {
            findActiveForVehicle(vehicleId)?.let { assignment -> result[vehicleId] = assignment }
        }
        return result
    }
}

/** Use cases for linking vendors to vehicles and ending active shifts. */
interface VehicleAssignmentService : VehicleAssignmentBatchQueryService {
    /**
     * Links a vendor to a vehicle, replacing an active assignment only when its ID matches
     * [expectedCurrentAssignmentId]. Null means the caller expects no active assignment. Linking to
     * the same already-active target remains an unchanged success.
     */
    suspend fun link(
        vendorUserId: Long,
        vehicleId: Long,
        sessionFamilyId: String,
        shareLocationWithCustomers: Boolean,
        expectedCurrentAssignmentId: Long?,
        actorCapacity: DriverActorCapacity = DriverActorCapacity.EMPLOYEE,
        driverContactSharingEnabled: Boolean = false,
    ): AppResult<VehicleAssignment, VehicleAssignmentError>

    /** Ends the vendor's active assignment to the specified vehicle. */
    suspend fun unlink(
        vendorUserId: Long,
        vehicleId: Long,
    ): AppResult<Unit, VehicleAssignmentError>

    /** Ends a vehicle's active assignment when the caller is an authorized company admin. */
    suspend fun endActiveAssignment(
        adminUserId: Long,
        vehicleId: Long,
    ): AppResult<Unit, VehicleAssignmentError>

    /**
     * Ends [vendorUserId]'s active assignment, but only if it's for a vehicle owned by
     * [companyId] — returns the ended assignment, or `null` if there was no matching assignment.
     *
     * This deliberately does not record a sync event or notify the live hub. The caller must
     * batch the returned assignment change with any other affected entities in the same business
     * transaction, then call [notifyEndedAssignments] after commit. A non-null result has
     * [VehicleAssignment.endedAt] set.
     *
     * Trust boundary: unlike [endActiveAssignment], this performs **no permission check of its
     * own**. It's an internal cross-feature primitive for callers that have *already* established
     * permission — never expose this directly behind a route.
     */
    suspend fun endActiveAssignmentForVendorInCompany(
        vendorUserId: Long,
        companyId: Long,
    ): VehicleAssignment?

    /**
     * Ends the active assignment, if any, of every one of [companyId]'s vehicles — for a company
     * that's about to be deleted wholesale, so none of its vehicles are left stuck showing "still
     * driving" on the live map forever once the DB cascade removes the underlying rows.
     *
     * Same trust boundary as [endActiveAssignmentForVendorInCompany]: no permission check of its
     * own, an internal primitive for a caller (company deletion) that already validated the caller
     * may do this. Returns only assignments this call actually ended so the caller can notify the
     * live hub after commit; every returned assignment has [VehicleAssignment.endedAt] set. Use
     * [findAllForCompany] for the complete history whose rows are removed by the company cascade
     * and need sync tombstones.
     */
    suspend fun endAllActiveAssignmentsForCompany(companyId: Long): List<VehicleAssignment>

    /** Lists the assignment history associated with [companyId]. */
    suspend fun findAllForCompany(companyId: Long): List<VehicleAssignment>

    /** Lists active assignments associated with vehicles in [companyId]. */
    suspend fun findActiveForCompany(companyId: Long): List<VehicleAssignment> =
        findAllForCompany(companyId).filter { it.isActive }

    /**
     * Clears these ended shifts from the live location hub. Call only after the transaction that
     * ended them has committed; the hub is an in-memory/relay side effect, not transactional data.
     */
    fun notifyEndedAssignments(assignments: List<VehicleAssignment>)

    /** Returns the active assignment belonging to a vendor, if one exists. */
    suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment?

    /** Returns active shift details and whether [sessionFamilyId] may submit telemetry. */
    suspend fun findActiveDetailsForVendor(
        vendorUserId: Long,
        sessionFamilyId: String? = null,
    ): ActiveVehicleAssignment?

    /** Records when telemetry was received and reports whether it was accepted. */
    suspend fun recordTelemetryReceived(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
        receivedAt: Instant,
    ): Boolean = false

    /** Reserves a contiguous server-ordered sequence range for this accepted telemetry batch. */
    suspend fun reserveTelemetrySequences(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
        pointCount: Int,
    ): TelemetrySequenceReservation? = null
}
