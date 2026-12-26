/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.domain.model

import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import java.time.Instant

enum class PrivacyExportScope {
    ACCESS,
    PORTABILITY,
}

enum class PrivacyRightsError {
    USER_NOT_FOUND,
    INVALID_RESTRICTION_STATE,
    INVALID_RESTRICTION_REASON,
    INVALID_EXPORT_SCOPE,
}

data class ExportedUserProfile(
    val id: Long,
    val email: String,
    val name: String,
    val role: UserRole,
    val emailVerified: Boolean,
    val phoneNumber: String?,
    val phoneNumberVisible: Boolean,
    val whatsappNumber: String?,
    val whatsappVisible: Boolean,
    val viberNumber: String?,
    val viberVisible: Boolean,
    val messengerUsername: String?,
    val messengerVisible: Boolean,
    val processingRestrictionState: ProcessingRestrictionState,
    val restrictedAt: Instant?,
    val restrictionReason: String?,
)

data class ExportedCompanyMembership(
    val companyId: Long,
    val role: CompanyRole,
    val joinedAt: Instant,
)

data class ExportedSavedLocation(
    val id: Long,
    val label: String,
    val latitude: Double,
    val longitude: Double,
    val radiusKm: Double,
    val createdAt: Instant,
)

data class ExportedCompanyFavorite(
    val companyId: Long,
    val createdAt: Instant,
)

data class ExportedVehicleAssignment(
    val id: Long,
    val vehicleId: Long,
    val companyId: Long,
    val startedAt: Instant,
    val endedAt: Instant?,
    val shiftDurationSeconds: Long?,
    val sharesLocationWithCustomers: Boolean,
    val actorCapacity: DriverActorCapacity,
)

data class ExportedDeviceInstallation(
    val id: Long,
    val installationId: String,
    val platform: DevicePlatform,
    val createdAt: Instant,
    val updatedAt: Instant,
    val registrationVersion: Long,
)

data class ExportedVehiclePing(
    val vehicleId: Long,
    val sentAt: Instant,
)

data class ExportRetentionWindows(
    val syncEventsRetentionDays: Int,
    val proximityNotificationsRetentionDays: Int,
    val securityAuditLogRetentionDays: Int,
    val vehicleLocationsRetentionHours: Int,
    val vehicleAccessAuditLogRetentionDays: Int,
    val deviceInstallationIdleDays: Int,
)

data class PrivacyExportMetadataConfig(
    val retentionWindows: ExportRetentionWindows =
        ExportRetentionWindows(
            syncEventsRetentionDays = 30,
            proximityNotificationsRetentionDays = 30,
            securityAuditLogRetentionDays = 365,
            vehicleLocationsRetentionHours = 72,
            vehicleAccessAuditLogRetentionDays = 180,
            deviceInstallationIdleDays = 90,
        ),
    val configuredProcessors: List<String> = listOf("PostgreSQL (primary relational database)"),
)

data class ExportMetadata(
    val exportedAt: Instant,
    val legalBasisSummary: List<String>,
    val retentionWindows: ExportRetentionWindows,
    val configuredProcessors: List<String>,
    val rightsSummary: List<String>,
    val supervisoryAuthority: String,
    val enumLegend: Map<String, Map<String, String>>,
)

data class PersonalDataExportSnapshot(
    val profile: ExportedUserProfile,
    val companyMemberships: List<ExportedCompanyMembership>,
    val savedLocations: List<ExportedSavedLocation>,
    val companyFavorites: List<ExportedCompanyFavorite>,
    val vehicleAssignments: List<ExportedVehicleAssignment>,
    val consents: List<ConsentRecord>,
    val policyAcknowledgements: List<UserPolicyAcknowledgement>,
    val deviceInstallations: List<ExportedDeviceInstallation> = emptyList(),
    val vehiclePings: List<ExportedVehiclePing> = emptyList(),
)

data class PersonalDataExport(
    val scope: PrivacyExportScope,
    val exportedAt: Instant,
    val profile: ExportedUserProfile,
    val companyMemberships: List<ExportedCompanyMembership>?,
    val savedLocations: List<ExportedSavedLocation>,
    val companyFavorites: List<ExportedCompanyFavorite>,
    val vehicleAssignments: List<ExportedVehicleAssignment>,
    val consents: List<ConsentRecord>,
    val policyAcknowledgements: List<UserPolicyAcknowledgement>?,
    val deviceInstallations: List<ExportedDeviceInstallation>? = null,
    val vehiclePings: List<ExportedVehiclePing>? = null,
    val metadata: ExportMetadata?,
)
