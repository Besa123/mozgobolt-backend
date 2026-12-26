/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing.dto.response

import kotlinx.serialization.Serializable

@Serializable
data class ExportedUserProfileResponseDto(
    val id: Long,
    val email: String,
    val name: String,
    val role: String,
    val emailVerified: Boolean,
    val phoneNumber: String?,
    val phoneNumberVisible: Boolean,
    val whatsappNumber: String?,
    val whatsappVisible: Boolean,
    val viberNumber: String?,
    val viberVisible: Boolean,
    val messengerUsername: String?,
    val messengerVisible: Boolean,
    val processingRestrictionState: String,
    val restrictedAt: String?,
    val restrictionReason: String?,
)

@Serializable
data class ExportedCompanyMembershipResponseDto(
    val companyId: Long,
    val role: String,
    val joinedAt: String,
)

@Serializable
data class ExportedSavedLocationResponseDto(
    val id: Long,
    val label: String,
    val latitude: Double,
    val longitude: Double,
    val radiusKm: Double,
    val createdAt: String,
)

@Serializable
data class ExportedCompanyFavoriteResponseDto(
    val companyId: Long,
    val createdAt: String,
)

@Serializable
data class ExportedVehicleAssignmentResponseDto(
    val id: Long,
    val vehicleId: Long,
    val companyId: Long,
    val startedAt: String,
    val endedAt: String?,
    val shiftDurationSeconds: Long?,
    val sharesLocationWithCustomers: Boolean,
    val actorCapacity: String,
)

@Serializable
data class ExportedDeviceInstallationResponseDto(
    val id: Long,
    val installationId: String,
    val platform: String,
    val createdAt: String,
    val updatedAt: String,
    val registrationVersion: Long,
)

@Serializable
data class ExportedVehiclePingResponseDto(
    val vehicleId: Long,
    val sentAt: String,
)

@Serializable
data class ExportRetentionWindowsResponseDto(
    val syncEventsRetentionDays: Int,
    val proximityNotificationsRetentionDays: Int,
    val securityAuditLogRetentionDays: Int,
    val vehicleLocationsRetentionHours: Int,
    val vehicleAccessAuditLogRetentionDays: Int,
    val deviceInstallationIdleDays: Int,
)

@Serializable
data class ExportMetadataResponseDto(
    val exportedAt: String,
    val legalBasisSummary: List<String>,
    val retentionWindows: ExportRetentionWindowsResponseDto,
    val configuredProcessors: List<String>,
    val rightsSummary: List<String>,
    val supervisoryAuthority: String,
    val enumLegend: Map<String, Map<String, String>>,
)

@Serializable
data class PersonalDataExportResponseDto(
    val scope: String,
    val exportedAt: String,
    val profile: ExportedUserProfileResponseDto,
    val companyMemberships: List<ExportedCompanyMembershipResponseDto>?,
    val savedLocations: List<ExportedSavedLocationResponseDto>,
    val companyFavorites: List<ExportedCompanyFavoriteResponseDto>,
    val vehicleAssignments: List<ExportedVehicleAssignmentResponseDto>,
    val consents: List<ConsentRecordResponseDto>,
    val policyAcknowledgements: List<UserPolicyAcknowledgementResponseDto>?,
    val deviceInstallations: List<ExportedDeviceInstallationResponseDto>? = null,
    val vehiclePings: List<ExportedVehiclePingResponseDto>? = null,
    val metadata: ExportMetadataResponseDto?,
)
