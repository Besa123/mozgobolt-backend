/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.domain

import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.TelemetrySequenceReservation
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import java.time.Instant

/** Write operations for vehicle assignments and their active-shift state. */
interface VehicleAssignmentCommandRepository {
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

    /** Starts an assignment bound to the authenticated session and explicit shift compliance options. */
    suspend fun startAssignment(
        vehicleId: Long,
        vendorUserId: Long,
        startedAt: Instant,
        locationSharingConsentedAt: Instant?,
        sessionFamilyId: String?,
        actorCapacity: DriverActorCapacity = DriverActorCapacity.EMPLOYEE,
        isDriverContactSharingEnabled: Boolean = false,
    ): VehicleAssignment?

    /** Pauses tracking for an active, unpaused assignment and opens a pause interval. */
    suspend fun pauseActiveAssignment(
        assignmentId: Long,
        companyId: Long,
        pausedAt: Instant,
    ): VehicleAssignment? = null

    /** Resumes tracking for an active, paused assignment and closes its open pause interval. */
    suspend fun resumeActiveAssignment(
        assignmentId: Long,
        resumedAt: Instant,
    ): VehicleAssignment? = null

    /** Updates the assignment's last telemetry time and binds it to [sessionFamilyId]. */
    suspend fun recordTelemetryReceived(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
        receivedAt: Instant,
    ): Boolean = false

    /**
     * Acquires a `FOR NO KEY UPDATE` lock on the active assignment row if it is still active,
     * owned by [vendorUserId], and bound to [sessionFamilyId] (or unbound).
     */
    suspend fun lockActiveAssignmentForTelemetry(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
    ): Boolean = true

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

    /** Ends an assignment while persisting its computed [shiftDurationSeconds] (`Mt. § 134`). */
    suspend fun endAssignment(
        id: Long,
        endedAt: Instant,
        shiftDurationSeconds: Long?,
    ): Boolean = endAssignment(id, endedAt)
}
