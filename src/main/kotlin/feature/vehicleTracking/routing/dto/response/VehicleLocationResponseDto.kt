/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.routing.dto.response

import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import com.mozgobolt.feature.vehicleTracking.domain.liveLocationExpiresAt
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.domain.roundBuyerCoordinate
import com.mozgobolt.feature.vehicleTracking.domain.roundBuyerTimestamp
import kotlinx.serialization.Serializable
import java.time.Instant

@Serializable
data class VehicleLocationResponseDto(
    val vehicleAlias: String,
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
    val offlineVehicleAliases: List<String>,
    val area: LiveDiscoveryAreaResponseDto? = null,
)

internal fun VehicleLocationUpdate.toLiveResponseDto(
    asOf: Instant,
    aliasCodec: LiveVehicleAliasCodec,
): VehicleLocationResponseDto? {
    val expiresAt = liveLocationExpiresAt()
    if (expiresAt <= asOf) return null

    return VehicleLocationResponseDto(
        vehicleAlias = aliasCodec.encode(vehicleId = vehicleId, assignmentId = assignmentId, asOf = asOf),
        latitude = roundBuyerCoordinate(latitude),
        longitude = roundBuyerCoordinate(longitude),
        recordedAt = roundBuyerTimestamp(recordedAt).toString(),
        expiresAt = roundBuyerTimestamp(expiresAt).toString(),
    )
}
