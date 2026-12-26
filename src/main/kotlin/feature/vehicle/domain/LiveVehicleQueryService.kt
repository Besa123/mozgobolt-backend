/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.vehicle.domain.model.LiveVehicleDetails
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehiclePictureResult
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec

/** Buyer-facing live-map queries backed by rotating ephemeral vehicle aliases. */
interface LiveVehicleQueryService {
    /** Resolves an active, unpaused, customer-sharing vehicle by rotating live-map [alias]. */
    suspend fun findLiveVehicleByAlias(
        alias: String,
        codec: LiveVehicleAliasCodec,
    ): AppResult<LiveVehicleDetails, VehicleError>

    /** Conditional picture lookup for an active, unpaused, customer-sharing vehicle by [alias]. */
    suspend fun getLiveVehiclePictureByAlias(
        alias: String,
        codec: LiveVehicleAliasCodec,
        isNotModified: (Long) -> Boolean = { false },
    ): AppResult<VehiclePictureResult, VehicleError>
}
