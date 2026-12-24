/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.routing.dto.response

import com.mozgobolt.feature.vehicleTracking.domain.liveLocationExpiresAt
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.domain.roundBuyerCoordinate
import kotlinx.serialization.Serializable
import java.time.Instant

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
        latitude = roundBuyerCoordinate(latitude),
        longitude = roundBuyerCoordinate(longitude),
        recordedAt = recordedAt.toString(),
        expiresAt = expiresAt.toString(),
    )
}
