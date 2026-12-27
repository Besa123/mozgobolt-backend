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
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

private fun canViewDriverDetails(
    vendorUserId: Long,
    viewerUserId: Long?,
    callerRole: CompanyRole?,
): Boolean = callerRole == CompanyRole.ADMIN || vendorUserId == viewerUserId

/** Adds visible contact methods without exposing company-only or peer-driver details. */
internal suspend fun Vehicle.toResponseDtoWithDriverInfo(
    vehicleAssignmentService: VehicleAssignmentService,
    userService: UserService,
    viewerUserId: Long? = null,
    callerRole: CompanyRole? = CompanyRole.ADMIN,
): VehicleResponseDto {
    val activeAssignment = vehicleAssignmentService.findActiveForVehicle(id)
    val contactInfo =
        if (activeAssignment != null && canViewDriverDetails(activeAssignment.vendorUserId, viewerUserId, callerRole)) {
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

/**
 * Pre-fetches active assignments and authorized driver contacts for a vehicle page in at most two
 * batch calls, excluding peer drivers for non-admin callers before querying [userService].
 */
internal suspend fun List<Vehicle>.loadCompanyVehicleDriverMaps(
    vehicleAssignmentService: VehicleAssignmentService,
    userService: UserService,
    viewerUserId: Long? = null,
    callerRole: CompanyRole = CompanyRole.MEMBER,
): CompanyVehicleDriverMaps {
    if (isEmpty()) {
        return CompanyVehicleDriverMaps(emptyMap(), emptyMap())
    }
    val activeAssignmentsByVehicleId = vehicleAssignmentService.findActiveForVehicles(map(Vehicle::id))
    val authorizedVendorUserIds =
        activeAssignmentsByVehicleId.values
            .asSequence()
            .map(VehicleAssignment::vendorUserId)
            .filter { vendorUserId -> canViewDriverDetails(vendorUserId, viewerUserId, callerRole) }
            .toSet()
    val contactsByUserId =
        if (authorizedVendorUserIds.isEmpty()) {
            emptyMap()
        } else {
            userService.findContactInfosByIds(authorizedVendorUserIds)
        }
    return CompanyVehicleDriverMaps(
        activeAssignmentsByVehicleId = activeAssignmentsByVehicleId,
        contactsByUserId = contactsByUserId,
    )
}

/** Maps a company vehicle using pre-fetched [driverMaps] with zero per-vehicle queries. */
internal fun Vehicle.toCompanyResponseDto(
    driverMaps: CompanyVehicleDriverMaps,
    viewerUserId: Long? = null,
    callerRole: CompanyRole = CompanyRole.MEMBER,
): CompanyVehicleResponseDto {
    val activeAssignment =
        driverMaps.activeAssignmentsByVehicleId[id]
            ?: return toCompanyVehicleResponseDto(currentDriverInfo = null)
    if (!canViewDriverDetails(activeAssignment.vendorUserId, viewerUserId, callerRole)) {
        return toCompanyVehicleResponseDto(
            currentDriverInfo = null,
            availabilityOverride = VehicleAvailability.IN_USE,
        )
    }
    val contactInfo = driverMaps.contactsByUserId[activeAssignment.vendorUserId]
    if (contactInfo != null && contactInfo.displayName.isBlank()) {
        logger.warn {
            "Active driver ${activeAssignment.vendorUserId} on vehicle $id has blank displayName; " +
                "omitting driver details"
        }
        return toCompanyVehicleResponseDto(
            currentDriverInfo = null,
            availabilityOverride = VehicleAvailability.IN_USE,
        )
    }
    return toCompanyVehicleResponseDto(contactInfo)
}

/** Batch-enriches company vehicles with visible driver identity and availability. */
internal suspend fun List<Vehicle>.toCompanyResponseDtosWithDriverInfo(
    vehicleAssignmentService: VehicleAssignmentService,
    userService: UserService,
    viewerUserId: Long? = null,
    callerRole: CompanyRole = CompanyRole.MEMBER,
): List<CompanyVehicleResponseDto> {
    val driverMaps =
        loadCompanyVehicleDriverMaps(
            vehicleAssignmentService = vehicleAssignmentService,
            userService = userService,
            viewerUserId = viewerUserId,
            callerRole = callerRole,
        )
    return map { vehicle ->
        vehicle.toCompanyResponseDto(
            driverMaps = driverMaps,
            viewerUserId = viewerUserId,
            callerRole = callerRole,
        )
    }
}

/** Adds the company-only driver identity and availability for a company-scoped vehicle response. */
@Suppress("RedundantSuspendModifier") // Detekt K1 misses suspend resolution on loadCompanyVehicleDriverMaps.
internal suspend fun Vehicle.toCompanyResponseDtoWithDriverInfo(
    vehicleAssignmentService: VehicleAssignmentService,
    userService: UserService,
    viewerUserId: Long? = null,
    callerRole: CompanyRole = CompanyRole.MEMBER,
): CompanyVehicleResponseDto {
    val driverMaps =
        listOf(this).loadCompanyVehicleDriverMaps(
            vehicleAssignmentService = vehicleAssignmentService,
            userService = userService,
            viewerUserId = viewerUserId,
            callerRole = callerRole,
        )
    return toCompanyResponseDto(
        driverMaps = driverMaps,
        viewerUserId = viewerUserId,
        callerRole = callerRole,
    )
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
