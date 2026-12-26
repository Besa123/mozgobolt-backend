/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.service

import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentPauseInterval
import java.time.Duration
import java.time.Instant
import kotlin.math.max

internal fun computeShiftDurationSeconds(
    startedAt: Instant,
    endedAt: Instant,
    pauseIntervals: List<VehicleAssignmentPauseInterval>,
): Long {
    val totalSeconds = Duration.between(startedAt, endedAt).seconds.coerceAtLeast(0L)
    val totalPausedSeconds =
        pauseIntervals.sumOf { interval ->
            val effectiveStart = maxOf(startedAt, interval.pausedAt)
            val effectiveEnd = minOf(endedAt, interval.resumedAt ?: endedAt)
            if (effectiveEnd.isAfter(effectiveStart)) {
                Duration.between(effectiveStart, effectiveEnd).seconds
            } else {
                0L
            }
        }
    return max(0L, totalSeconds - totalPausedSeconds)
}
