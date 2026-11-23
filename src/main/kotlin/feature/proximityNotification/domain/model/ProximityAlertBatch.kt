/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.domain.model

import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint

/** One accepted telemetry coordinate carrying its assignment-scoped database sequence. */
data class ProximityAlertPoint(
    val locationSequence: Long,
    val geoPoint: GeoPoint,
) {
    init {
        require(locationSequence > 0) { "Proximity alert sequence must be positive." }
    }

    override fun toString(): String = "ProximityAlertPoint(locationSequence=$locationSequence, geoPoint=<redacted>)"
}

/**
 * Accepted points from one assignment reservation. The reserved high-water mark lets PostgreSQL
 * reject a delayed batch after any later batch has been reserved.
 */
class ProximityAlertBatch(
    val vehicleId: Long,
    val assignmentId: Long,
    val companyId: Long,
    val latestReservedLocationSequence: Long,
    points: List<ProximityAlertPoint>,
) {
    val points: List<ProximityAlertPoint> = points.toList()

    init {
        require(latestReservedLocationSequence > 0) {
            "Proximity alert batch must have a reserved location sequence."
        }
        require(this.points.isNotEmpty()) { "Proximity alert batch must contain at least one point." }
        require(this.points.last().locationSequence <= latestReservedLocationSequence) {
            "Proximity alert points cannot exceed the batch's reserved sequence."
        }
        require(
            this.points
                .zipWithNext()
                .all { (previous, current) -> previous.locationSequence < current.locationSequence },
        ) {
            "Proximity alert points must be in increasing sequence order."
        }
    }
}
