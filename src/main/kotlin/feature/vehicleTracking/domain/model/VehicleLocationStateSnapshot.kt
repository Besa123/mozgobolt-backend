/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain.model

import java.time.Instant

/** Current assignment facts needed to reconcile a process-local live-location cache. */
data class ActiveVehicleLocationAssignmentSnapshot(
    val vehicleId: Long,
    val assignmentId: Long,
    val vendorUserId: Long,
    val startedAt: Instant,
    val sharesLocationWithCustomers: Boolean,
    /** Highest server-reserved sequence, including points already outside the live freshness window. */
    val lastLocationSequence: Long = 0,
)

/**
 * Persisted state used to seed or repair one process's volatile live-location cache.
 * [latestLocations] contains at most one recently received, consented position per active assignment.
 * [latestAssignmentIdsByVehicle] also includes ended assignments so a process can reject delayed
 * relay messages after restart without expiring a local fence by elapsed time.
 */
data class VehicleLocationStateSnapshot(
    val activeAssignments: List<ActiveVehicleLocationAssignmentSnapshot>,
    val latestLocations: List<VehicleLocationUpdate>,
    /** Latest assignment ID per vehicle, including ended assignments, to seed stale-event fences. */
    val latestAssignmentIdsByVehicle: Map<Long, Long> = emptyMap(),
)
