/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import java.time.Duration
import java.time.Instant

private const val MILLIS_PER_HOUR = 3_600_000.0

/**
 * Guards against a classic GPS-hardware artifact: a brief loss of signal (a tunnel, an
 * underground garage) followed by reacquisition can report a wildly inaccurate fix for a few
 * seconds, which would otherwise show the vehicle teleporting on the live map. This rejects a
 * point only when it implies a physically impossible speed since the vehicle's last known
 * position — deliberately generous (see [MAX_PLAUSIBLE_SPEED_KMH]) so it never second-guesses
 * genuine fast driving, only outright teleports.
 */
object GpsPlausibility {
    /** Maximum accepted vehicle speed in kilometers per hour. */
    const val MAX_PLAUSIBLE_SPEED_KMH = 200.0

    // How far apart two points may be when their ordering is ambiguous (a non-positive elapsed
    // time — a batching quirk, not a GPS artifact) for the later one to still count as jitter
    // around the same real position, not a genuinely different one. Deliberately generous, same
    // spirit as MAX_PLAUSIBLE_SPEED_KMH — this only needs to catch outright teleports, not
    // second-guess ordinary GPS noise.

    /** Maximum tolerated movement in kilometers when timestamp ordering is ambiguous. */
    const val MAX_PLAUSIBLE_JITTER_DISTANCE_KM = 0.5

    /** Maximum accepted age of an offline-recorded point relative to server receipt time. */
    val MAX_OFFLINE_RECORDED_AGE: Duration = Duration.ofMinutes(15)

    /** Maximum tolerated device-clock skew ahead of server receipt time. */
    val MAX_FUTURE_SKEW: Duration = Duration.ofMinutes(2)

    /** Reports whether [recordedAt] falls within the allowed offline-age and future-skew window. */
    fun isTimestampWithinWindow(
        recordedAt: Instant,
        receivedAt: Instant,
    ): Boolean =
        !recordedAt.isBefore(receivedAt.minus(MAX_OFFLINE_RECORDED_AGE)) &&
            !recordedAt.isAfter(receivedAt.plus(MAX_FUTURE_SKEW))

    /** Reports whether a candidate point is plausible relative to the preceding point. */
    fun isPlausibleMovement(
        previous: VehicleLocationUpdate?,
        candidateLatitude: Double,
        candidateLongitude: Double,
        candidateRecordedAt: Instant,
        candidateReceivedAt: Instant = candidateRecordedAt,
    ): Boolean {
        if (!isTimestampWithinWindow(candidateRecordedAt, candidateReceivedAt)) return false
        if (previous == null) return true // nothing to compare a vehicle's first-ever ping against

        val distanceKm =
            haversineKm(
                lat1 = previous.latitude,
                lon1 = previous.longitude,
                lat2 = candidateLatitude,
                lon2 = candidateLongitude,
            )
        val elapsed =
            effectiveElapsedDuration(
                previous = previous,
                candidateRecordedAt = candidateRecordedAt,
                candidateReceivedAt = candidateReceivedAt,
            )

        // A non-positive elapsed time means there's no meaningful speed to compute, but a large
        // implied jump is still physically impossible regardless of ordering ambiguity — a vehicle
        // cannot really be far from where it just was at (about) the same instant. Only a
        // jitter-scale distance gets the benefit of the doubt here.
        return if (elapsed.isZero || elapsed.isNegative) {
            distanceKm <= MAX_PLAUSIBLE_JITTER_DISTANCE_KM
        } else {
            distanceKm / (elapsed.toMillis() / MILLIS_PER_HOUR) <= MAX_PLAUSIBLE_SPEED_KMH
        }
    }

    private fun effectiveElapsedDuration(
        previous: VehicleLocationUpdate,
        candidateRecordedAt: Instant,
        candidateReceivedAt: Instant,
    ): Duration {
        val eventTimeElapsed = Duration.between(previous.recordedAt, candidateRecordedAt)
        val receivedTimeElapsed = Duration.between(previous.receivedAt, candidateReceivedAt)
        return if (eventTimeElapsed > Duration.ZERO && !candidateRecordedAt.isAfter(candidateReceivedAt)) {
            if (receivedTimeElapsed > Duration.ZERO && eventTimeElapsed > receivedTimeElapsed) {
                receivedTimeElapsed
            } else {
                eventTimeElapsed
            }
        } else {
            receivedTimeElapsed
        }
    }
}
