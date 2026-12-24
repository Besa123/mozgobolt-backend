/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.routing.dto.response

import com.mozgobolt.feature.vehicleTracking.domain.liveLocationExpiresAt
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import kotlinx.serialization.Serializable
import java.time.Instant
import kotlin.math.round

private const val BUYER_COORDINATE_PRECISION_SCALE = 10_000.0 // ~11m (4 decimal places) for street-level pickup

private fun coarsenCoordinate(value: Double): Double =
    round(value * BUYER_COORDINATE_PRECISION_SCALE) / BUYER_COORDINATE_PRECISION_SCALE

@Serializable
data class VehicleLocationResponseDto(
    val vehicleId: Long,
    val latitude: Double,
    val longitude: Double,
    val recordedAt: String,
    val expiresAt: String? = null,
)

@Serializable
data class LiveDiscoveryAreaResponseDto(
    val latitude: Double,
    val longitude: Double,
    val radiusKm: Double,
)

@Serializable
data class VehicleLocationBatchResponseDto(
    val positions: List<VehicleLocationResponseDto>,
    val offlineVehicleIds: List<Long>,
    val area: LiveDiscoveryAreaResponseDto? = null,
)

internal fun VehicleLocationUpdate.toLiveResponseDto(asOf: Instant): VehicleLocationResponseDto? {
    val expiresAt = liveLocationExpiresAt()
    if (expiresAt <= asOf) return null

    return VehicleLocationResponseDto(
        vehicleId = vehicleId,
        latitude = coarsenCoordinate(latitude),
        longitude = coarsenCoordinate(longitude),
        recordedAt = recordedAt.toString(),
        expiresAt = expiresAt.toString(),
    )
}
