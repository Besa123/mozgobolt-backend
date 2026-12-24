/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

/** Operational measurements for proximity-alert candidate evaluation and notification. */
interface ProximityMetrics {
    /** Records one proximity-alert batch evaluation duration. */
    fun recordProximityAlertEvaluation(elapsedNanos: Long)

    /** Records the database-backed lookup of saved-location candidates for one company. */
    fun recordProximityCandidateLookup(elapsedNanos: Long)

    /** Records distance classification for one telemetry point chunk. */
    fun recordProximityCandidatePartition(elapsedNanos: Long)

    /** Records the state transaction, including its point savepoints and commit. */
    fun recordProximityStateChunk(elapsedNanos: Long)

    /** Records post-commit device lookup and push delivery for one state chunk. */
    fun recordProximityNotificationDispatch(elapsedNanos: Long)

    /** Records a proximity-alert batch dropped because the bounded async queue was full. */
    fun recordProximityAlertDropped()
}
