/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.domain.model

import java.time.Instant

data class VehicleAssignment(
    val id: Long,
    val vehicleId: Long,
    val vendorUserId: Long,
    val startedAt: Instant,
    val endedAt: Instant? = null,
    val locationSharingConsentedAt: Instant? = null,
    val lastTelemetryAt: Instant? = null,
    val sessionFamilyId: String? = null,
    val trackingPaused: Boolean = false,
    val trackingPausedAt: Instant? = null,
    val actorCapacity: DriverActorCapacity = DriverActorCapacity.EMPLOYEE,
    val driverContactSharingEnabled: Boolean = false,
    val shiftDurationSeconds: Long? = null,
    val shiftDistanceMeters: Double? = null,
) {
    val isActive: Boolean
        get() = endedAt == null

    val sharesLocationWithCustomers: Boolean
        get() = locationSharingConsentedAt != null
}
