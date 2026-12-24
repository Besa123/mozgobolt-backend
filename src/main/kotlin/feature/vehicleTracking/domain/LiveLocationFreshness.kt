/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import java.time.Duration
import java.time.Instant

internal val LIVE_LOCATION_FRESHNESS: Duration = Duration.ofMinutes(5)

internal fun liveLocationCutoff(
    asOf: Instant,
    staleAfter: Duration = LIVE_LOCATION_FRESHNESS,
): Instant {
    require(staleAfter > Duration.ZERO) { "Live-location staleness window must be positive" }
    return asOf.minus(staleAfter)
}

internal fun VehicleLocationUpdate.isFreshAtReceipt(): Boolean =
    recordedAt in liveLocationCutoff(receivedAt)..receivedAt

internal fun VehicleLocationUpdate.liveLocationExpiresAt(): Instant =
    minOf(recordedAt, receivedAt).plus(LIVE_LOCATION_FRESHNESS)

internal fun VehicleLocationUpdate.remainingLiveNanos(asOf: Instant): Long {
    val expiresAt = liveLocationExpiresAt()
    if (expiresAt <= asOf) return 0L
    // A database clock ahead of this process must not extend the local freshness window.
    return minOf(Duration.between(asOf, expiresAt), LIVE_LOCATION_FRESHNESS).toNanos()
}
