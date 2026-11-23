/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain.model

/** Accepted telemetry whose in-memory and notification effects must wait until the write commits. */
data class TelemetryDispatchPlan(
    val vehicleId: Long,
    val assignmentId: Long,
    val companyId: Long?,
    val sharesLocationWithCustomers: Boolean,
    val updates: List<VehicleLocationUpdate>,
    val liveUpdates: List<VehicleLocationUpdate> = updates,
) {
    init {
        require(
            updates.all { update ->
                update.vehicleId == vehicleId &&
                    update.assignmentId == assignmentId &&
                    update.locationSequence > 0
            },
        ) {
            "Telemetry dispatch updates must belong to the reserved assignment sequence."
        }
        require(
            updates
                .zipWithNext()
                .all { (previous, current) -> previous.locationSequence < current.locationSequence },
        ) {
            "Telemetry dispatch updates must be in increasing sequence order."
        }
    }
}
