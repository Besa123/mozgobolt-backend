/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing.dto.response

import com.mozgobolt.feature.compliance.domain.model.ExportMetadata
import com.mozgobolt.feature.compliance.domain.model.ExportedCompanyFavorite
import com.mozgobolt.feature.compliance.domain.model.ExportedCompanyMembership
import com.mozgobolt.feature.compliance.domain.model.ExportedDeviceInstallation
import com.mozgobolt.feature.compliance.domain.model.ExportedSavedLocation
import com.mozgobolt.feature.compliance.domain.model.ExportedUserProfile
import com.mozgobolt.feature.compliance.domain.model.ExportedVehicleAssignment
import com.mozgobolt.feature.compliance.domain.model.ExportedVehiclePing
import com.mozgobolt.feature.compliance.domain.model.PersonalDataExport

fun PersonalDataExport.toResponseDto(): PersonalDataExportResponseDto =
    PersonalDataExportResponseDto(
        scope = scope.name,
        exportedAt = exportedAt.toString(),
        profile = profile.toResponseDto(),
        companyMemberships = companyMemberships?.map(ExportedCompanyMembership::toResponseDto),
        savedLocations = savedLocations.map(ExportedSavedLocation::toResponseDto),
        companyFavorites = companyFavorites.map(ExportedCompanyFavorite::toResponseDto),
        vehicleAssignments = vehicleAssignments.map(ExportedVehicleAssignment::toResponseDto),
        consents = consents.map { record -> record.toResponseDto() },
        policyAcknowledgements = policyAcknowledgements?.map { ack -> ack.toResponseDto() },
        deviceInstallations = deviceInstallations?.map(ExportedDeviceInstallation::toResponseDto),
        vehiclePings = vehiclePings?.map(ExportedVehiclePing::toResponseDto),
        metadata = metadata?.toResponseDto(),
    )

private fun ExportedUserProfile.toResponseDto(): ExportedUserProfileResponseDto =
    ExportedUserProfileResponseDto(
        id = id,
        email = email,
        name = name,
        role = role.name,
        emailVerified = emailVerified,
        phoneNumber = phoneNumber,
        phoneNumberVisible = phoneNumberVisible,
        whatsappNumber = whatsappNumber,
        whatsappVisible = whatsappVisible,
        viberNumber = viberNumber,
        viberVisible = viberVisible,
        messengerUsername = messengerUsername,
        messengerVisible = messengerVisible,
        processingRestrictionState = processingRestrictionState.name,
        restrictedAt = restrictedAt?.toString(),
        restrictionReason = restrictionReason,
    )

private fun ExportedCompanyMembership.toResponseDto(): ExportedCompanyMembershipResponseDto =
    ExportedCompanyMembershipResponseDto(
        companyId = companyId,
        role = role.name,
        joinedAt = joinedAt.toString(),
    )

private fun ExportedSavedLocation.toResponseDto(): ExportedSavedLocationResponseDto =
    ExportedSavedLocationResponseDto(
        id = id,
        label = label,
        latitude = latitude,
        longitude = longitude,
        radiusKm = radiusKm,
        createdAt = createdAt.toString(),
    )

private fun ExportedCompanyFavorite.toResponseDto(): ExportedCompanyFavoriteResponseDto =
    ExportedCompanyFavoriteResponseDto(
        companyId = companyId,
        createdAt = createdAt.toString(),
    )

private fun ExportedVehicleAssignment.toResponseDto(): ExportedVehicleAssignmentResponseDto =
    ExportedVehicleAssignmentResponseDto(
        id = id,
        vehicleId = vehicleId,
        companyId = companyId,
        startedAt = startedAt.toString(),
        endedAt = endedAt?.toString(),
        shiftDurationSeconds = shiftDurationSeconds,
        sharesLocationWithCustomers = sharesLocationWithCustomers,
        actorCapacity = actorCapacity.name,
    )

private fun ExportedDeviceInstallation.toResponseDto(): ExportedDeviceInstallationResponseDto =
    ExportedDeviceInstallationResponseDto(
        id = id,
        installationId = installationId,
        platform = platform.name,
        createdAt = createdAt.toString(),
        updatedAt = updatedAt.toString(),
        registrationVersion = registrationVersion,
    )

private fun ExportedVehiclePing.toResponseDto(): ExportedVehiclePingResponseDto =
    ExportedVehiclePingResponseDto(
        vehicleId = vehicleId,
        sentAt = sentAt.toString(),
    )

private fun ExportMetadata.toResponseDto(): ExportMetadataResponseDto =
    ExportMetadataResponseDto(
        exportedAt = exportedAt.toString(),
        legalBasisSummary = legalBasisSummary,
        retentionWindows =
            ExportRetentionWindowsResponseDto(
                syncEventsRetentionDays = retentionWindows.syncEventsRetentionDays,
                proximityNotificationsRetentionDays = retentionWindows.proximityNotificationsRetentionDays,
                securityAuditLogRetentionDays = retentionWindows.securityAuditLogRetentionDays,
                vehicleLocationsRetentionHours = retentionWindows.vehicleLocationsRetentionHours,
                vehicleAccessAuditLogRetentionDays = retentionWindows.vehicleAccessAuditLogRetentionDays,
                deviceInstallationIdleDays = retentionWindows.deviceInstallationIdleDays,
            ),
        configuredProcessors = configuredProcessors,
        rightsSummary = rightsSummary,
        supervisoryAuthority = supervisoryAuthority,
        enumLegend = enumLegend,
    )
