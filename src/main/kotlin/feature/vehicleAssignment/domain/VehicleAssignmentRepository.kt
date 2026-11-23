/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.domain

import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.TelemetrySequenceReservation
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import java.time.Instant

/** Persistence operations for vehicle assignments and their active-shift state. */
interface VehicleAssignmentRepository {
    /** Returns the database's current UTC time within the caller's active transaction. */
    suspend fun currentDatabaseTime(): Instant

    /** Finds the active assignment for a vendor, if one exists. */
    suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment?

    /** Finds the active assignment and associated vehicle details for a vendor. */
    suspend fun findActiveDetailsForVendor(vendorUserId: Long): ActiveVehicleAssignment?

    /** Finds the active assignment for a vehicle, if one exists. */
    suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment?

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
     * `null` means a concurrent request won the race first — the DB's partial unique indexes
     * (see the migration) are the actual guard; this only reports that it fired, it doesn't
     * retry. The caller (service layer) is responsible for turning that into the right domain
     * error rather than letting the underlying constraint violation surface as an exception.
     */
    suspend fun startAssignment(
        vehicleId: Long,
        vendorUserId: Long,
        startedAt: Instant,
    ): VehicleAssignment?

    /** Starts an assignment and records the vendor's location-sharing consent time. */
    suspend fun startAssignment(
        vehicleId: Long,
        vendorUserId: Long,
        startedAt: Instant,
        locationSharingConsentedAt: Instant?,
    ): VehicleAssignment?

    /** Starts an assignment bound to the authenticated session that initiated the shift. */
    suspend fun startAssignment(
        vehicleId: Long,
        vendorUserId: Long,
        startedAt: Instant,
        locationSharingConsentedAt: Instant?,
        sessionFamilyId: String?,
    ): VehicleAssignment?

    /** Updates the assignment's last telemetry time and binds it to [sessionFamilyId]. */
    suspend fun recordTelemetryReceived(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
        receivedAt: Instant,
    ): Boolean = false

    /**
     * Atomically reserves a contiguous, assignment-scoped sequence range for accepted points.
     * The persistence implementation uses PostgreSQL time for [TelemetrySequenceReservation.receivedAt].
     */
    suspend fun reserveTelemetrySequences(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
        pointCount: Int,
    ): TelemetrySequenceReservation? = null

    /** Ends an assignment and reports whether an active row was updated. */
    suspend fun endAssignment(
        id: Long,
        endedAt: Instant,
    ): Boolean
}
