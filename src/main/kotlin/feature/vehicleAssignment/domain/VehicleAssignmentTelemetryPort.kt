/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.domain

/** Locking operations required before telemetry deduplication and sequence reservation. */
fun interface VehicleAssignmentTelemetryPort {
    /**
     * Locks the active assignment row (`FOR NO KEY UPDATE`) before telemetry deduplication so
     * overlapping duplicate batches serialize before reserving sequences.
     */
    suspend fun lockActiveAssignmentForTelemetry(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
    ): Boolean
}
