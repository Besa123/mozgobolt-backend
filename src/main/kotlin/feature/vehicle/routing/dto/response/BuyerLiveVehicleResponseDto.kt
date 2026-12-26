/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing.dto.response

import kotlinx.serialization.Serializable

@Serializable
data class BuyerLiveVehicleResponseDto(
    val vehicleAlias: String,
    val companyId: Long,
    val companyName: String,
    val label: String,
    val hasPicture: Boolean,
    val pictureUrl: String?,
    val currentDriverPhoneNumber: String? = null,
    val currentDriverWhatsAppLink: String? = null,
    val currentDriverViberLink: String? = null,
    val currentDriverMessengerLink: String? = null,
)
