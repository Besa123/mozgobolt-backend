/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing

import com.mozgobolt.core.domain.contact.messengerLink
import com.mozgobolt.core.domain.contact.viberLink
import com.mozgobolt.core.domain.contact.whatsAppLink
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.user.domain.UserService
import com.mozgobolt.feature.vehicle.domain.model.LiveVehicleDetails
import com.mozgobolt.feature.vehicle.domain.model.PictureUrl
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicle.routing.dto.response.BuyerLiveVehicleResponseDto
import com.mozgobolt.feature.vehicle.routing.dto.response.CompanyVehicleResponseDto
import com.mozgobolt.feature.vehicle.routing.dto.response.VehicleAvailability
import com.mozgobolt.feature.vehicle.routing.dto.response.VehicleResponseDto
import com.mozgobolt.feature.vehicle.routing.dto.response.toCompanyVehicleResponseDto
import com.mozgobolt.feature.vehicle.routing.dto.response.toResponseDto
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService

/** Adds visible contact methods without exposing company-only or peer-driver details. */
internal suspend fun Vehicle.toResponseDtoWithDriverInfo(
    vehicleAssignmentService: VehicleAssignmentService,
    userService: UserService,
    viewerUserId: Long? = null,
    callerRole: CompanyRole? = CompanyRole.ADMIN,
): VehicleResponseDto {
    val activeAssignment = vehicleAssignmentService.findActiveForVehicle(id)
    val canSeeDriverDetails =
        activeAssignment != null &&
            (callerRole == CompanyRole.ADMIN || activeAssignment.vendorUserId == viewerUserId)
    val contactInfo =
        if (canSeeDriverDetails) {
            userService.findContactInfo(activeAssignment.vendorUserId)
        } else {
            null
        }
    return toResponseDto(
        currentDriverPhoneNumber = contactInfo?.phoneNumber,
        currentDriverWhatsAppLink = contactInfo?.run { whatsappNumber?.let(::whatsAppLink) },
        currentDriverViberLink = contactInfo?.run { viberNumber?.let(::viberLink) },
        currentDriverMessengerLink = contactInfo?.run { messengerUsername?.let(::messengerLink) },
    )
}

/** Adds the company-only driver identity and availability for a company-scoped vehicle response. */
internal suspend fun Vehicle.toCompanyResponseDtoWithDriverInfo(
    vehicleAssignmentService: VehicleAssignmentService,
    userService: UserService,
    viewerUserId: Long? = null,
    callerRole: CompanyRole = CompanyRole.ADMIN,
): CompanyVehicleResponseDto {
    val activeAssignment =
        vehicleAssignmentService.findActiveForVehicle(id)
            ?: return toCompanyVehicleResponseDto(currentDriverInfo = null)
    val canSeeDriverDetails =
        callerRole == CompanyRole.ADMIN || activeAssignment.vendorUserId == viewerUserId
    if (!canSeeDriverDetails) {
        return toCompanyVehicleResponseDto(
            currentDriverInfo = null,
            availabilityOverride = VehicleAvailability.IN_USE,
        )
    }
    val contactInfo = userService.findContactInfo(activeAssignment.vendorUserId)
    check(contactInfo?.run { displayName.isNotBlank() } != false) {
        "An active driver must have a non-blank display name"
    }
    return toCompanyVehicleResponseDto(contactInfo)
}

/** Builds the buyer-facing live vehicle response, omitting licensePlate and gating driver contact opt-in. */
internal suspend fun LiveVehicleDetails.toBuyerLiveResponseDtoWithDriverInfo(
    vehicleAlias: String,
    userService: UserService,
): BuyerLiveVehicleResponseDto {
    val hasPicture = !vehicle.pictureUrl.isNullOrBlank()
    val pictureUrl =
        when {
            !hasPicture -> null
            vehicle.pictureUrl == PictureUrl.selfRoute(vehicle.id) -> "/api/v1/live-vehicles/$vehicleAlias/picture"
            else -> vehicle.pictureUrl
        }
    val shouldShareContact =
        assignment.sharesLocationWithCustomers &&
            !assignment.trackingPaused &&
            assignment.driverContactSharingEnabled
    val contactInfo =
        if (shouldShareContact) {
            userService.findContactInfo(assignment.vendorUserId)
        } else {
            null
        }
    return BuyerLiveVehicleResponseDto(
        vehicleAlias = vehicleAlias,
        companyId = vehicle.companyId,
        companyName = companyName,
        label = vehicle.label,
        hasPicture = hasPicture,
        pictureUrl = pictureUrl,
        currentDriverPhoneNumber = contactInfo?.phoneNumber,
        currentDriverWhatsAppLink = contactInfo?.run { whatsappNumber?.let(::whatsAppLink) },
        currentDriverViberLink = contactInfo?.run { viberNumber?.let(::viberLink) },
        currentDriverMessengerLink = contactInfo?.run { messengerUsername?.let(::messengerLink) },
    )
}
