/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.data.repository

import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.feature.company.data.database.CompanyMembershipsTable
import com.mozgobolt.feature.companyFavorite.data.database.CompanyFavoritesTable
import com.mozgobolt.feature.compliance.data.database.ConsentRecordsTable
import com.mozgobolt.feature.compliance.data.database.UserPolicyAcknowledgementsTable
import com.mozgobolt.feature.compliance.data.mapper.toConsentRecord
import com.mozgobolt.feature.compliance.data.mapper.toUserPolicyAcknowledgement
import com.mozgobolt.feature.compliance.domain.PrivacyExportRepository
import com.mozgobolt.feature.compliance.domain.model.ConsentRecord
import com.mozgobolt.feature.compliance.domain.model.ExportedCompanyFavorite
import com.mozgobolt.feature.compliance.domain.model.ExportedCompanyMembership
import com.mozgobolt.feature.compliance.domain.model.ExportedDeviceInstallation
import com.mozgobolt.feature.compliance.domain.model.ExportedSavedLocation
import com.mozgobolt.feature.compliance.domain.model.ExportedUserProfile
import com.mozgobolt.feature.compliance.domain.model.ExportedVehicleAssignment
import com.mozgobolt.feature.compliance.domain.model.ExportedVehiclePing
import com.mozgobolt.feature.compliance.domain.model.PersonalDataExportSnapshot
import com.mozgobolt.feature.compliance.domain.model.UserPolicyAcknowledgement
import com.mozgobolt.feature.deviceInstallation.data.database.DeviceInstallationsTable
import com.mozgobolt.feature.savedLocation.data.database.UserSavedLocationsTable
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehiclePing.data.database.VehiclePingsTable
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select

private val EXPORTED_USER_COLUMNS =
    listOf(
        UsersTable.id,
        UsersTable.email,
        UsersTable.name,
        UsersTable.role,
        UsersTable.isEmailVerified,
        UsersTable.phoneNumber,
        UsersTable.phoneNumberVisible,
        UsersTable.whatsappNumber,
        UsersTable.whatsappVisible,
        UsersTable.viberNumber,
        UsersTable.viberVisible,
        UsersTable.messengerUsername,
        UsersTable.messengerVisible,
        UsersTable.processingRestrictionState,
        UsersTable.restrictedAt,
        UsersTable.restrictionReason,
    )

private val EXPORTED_CONSENT_COLUMNS =
    listOf(
        ConsentRecordsTable.id,
        ConsentRecordsTable.userId,
        ConsentRecordsTable.purpose,
        ConsentRecordsTable.action,
        ConsentRecordsTable.legalDocumentVersionId,
        ConsentRecordsTable.uiSurface,
        ConsentRecordsTable.method,
        ConsentRecordsTable.occurredAt,
        ConsentRecordsTable.expiresAt,
    )

private val EXPORTED_POLICY_ACK_COLUMNS =
    listOf(
        UserPolicyAcknowledgementsTable.id,
        UserPolicyAcknowledgementsTable.userId,
        UserPolicyAcknowledgementsTable.companyId,
        UserPolicyAcknowledgementsTable.actorCapacity,
        UserPolicyAcknowledgementsTable.legalDocumentVersionId,
        UserPolicyAcknowledgementsTable.noticeSha256,
        UserPolicyAcknowledgementsTable.acknowledgedAt,
    )

private val EXPORTED_DEVICE_INSTALLATION_COLUMNS =
    listOf(
        DeviceInstallationsTable.id,
        DeviceInstallationsTable.installationId,
        DeviceInstallationsTable.platform,
        DeviceInstallationsTable.createdAt,
        DeviceInstallationsTable.updatedAt,
        DeviceInstallationsTable.registrationVersion,
    )

class PrivacyExportRepositoryI : PrivacyExportRepository {
    override suspend fun findUserPersonalData(userId: Long): PersonalDataExportSnapshot? {
        setSystemRlsScopeInCurrentTransaction()
        val profile = findUserProfile(userId) ?: return null
        return PersonalDataExportSnapshot(
            profile = profile,
            companyMemberships = findCompanyMemberships(userId),
            savedLocations = findSavedLocations(userId),
            companyFavorites = findCompanyFavorites(userId),
            vehicleAssignments = findVehicleAssignments(userId),
            consents = findConsentRecords(userId),
            policyAcknowledgements = findPolicyAcknowledgements(userId),
            deviceInstallations = findDeviceInstallations(userId),
            vehiclePings = findVehiclePings(userId),
        )
    }

    private fun findUserProfile(userId: Long): ExportedUserProfile? =
        UsersTable
            .select(EXPORTED_USER_COLUMNS)
            .where { UsersTable.id eq userId }
            .singleOrNull()
            ?.let { row ->
                ExportedUserProfile(
                    id = row[UsersTable.id].value,
                    email = row[UsersTable.email],
                    name = row[UsersTable.name],
                    role = row[UsersTable.role],
                    emailVerified = row[UsersTable.isEmailVerified],
                    phoneNumber = row[UsersTable.phoneNumber],
                    phoneNumberVisible = row[UsersTable.phoneNumberVisible],
                    whatsappNumber = row[UsersTable.whatsappNumber],
                    whatsappVisible = row[UsersTable.whatsappVisible],
                    viberNumber = row[UsersTable.viberNumber],
                    viberVisible = row[UsersTable.viberVisible],
                    messengerUsername = row[UsersTable.messengerUsername],
                    messengerVisible = row[UsersTable.messengerVisible],
                    processingRestrictionState = row[UsersTable.processingRestrictionState],
                    restrictedAt = row[UsersTable.restrictedAt],
                    restrictionReason = row[UsersTable.restrictionReason],
                )
            }

    private fun findCompanyMemberships(userId: Long): List<ExportedCompanyMembership> =
        CompanyMembershipsTable
            .select(
                CompanyMembershipsTable.companyId,
                CompanyMembershipsTable.role,
                CompanyMembershipsTable.joinedAt,
            )
            .where { CompanyMembershipsTable.userId eq userId }
            .orderBy(
                CompanyMembershipsTable.joinedAt to SortOrder.ASC,
                CompanyMembershipsTable.id to SortOrder.ASC,
            )
            .map { row ->
                ExportedCompanyMembership(
                    companyId = row[CompanyMembershipsTable.companyId],
                    role = row[CompanyMembershipsTable.role],
                    joinedAt = row[CompanyMembershipsTable.joinedAt],
                )
            }

    private fun findSavedLocations(userId: Long): List<ExportedSavedLocation> =
        UserSavedLocationsTable
            .select(
                UserSavedLocationsTable.id,
                UserSavedLocationsTable.label,
                UserSavedLocationsTable.latitude,
                UserSavedLocationsTable.longitude,
                UserSavedLocationsTable.radiusKm,
                UserSavedLocationsTable.createdAt,
            )
            .where { UserSavedLocationsTable.userId eq userId }
            .orderBy(UserSavedLocationsTable.id to SortOrder.ASC)
            .map { row ->
                ExportedSavedLocation(
                    id = row[UserSavedLocationsTable.id].value,
                    label = row[UserSavedLocationsTable.label],
                    latitude = row[UserSavedLocationsTable.latitude].toDouble(),
                    longitude = row[UserSavedLocationsTable.longitude].toDouble(),
                    radiusKm = row[UserSavedLocationsTable.radiusKm].toDouble(),
                    createdAt = row[UserSavedLocationsTable.createdAt],
                )
            }

    private fun findCompanyFavorites(userId: Long): List<ExportedCompanyFavorite> =
        CompanyFavoritesTable
            .select(
                CompanyFavoritesTable.companyId,
                CompanyFavoritesTable.createdAt,
            )
            .where { CompanyFavoritesTable.userId eq userId }
            .orderBy(
                CompanyFavoritesTable.createdAt to SortOrder.ASC,
                CompanyFavoritesTable.companyId to SortOrder.ASC,
            )
            .map { row ->
                ExportedCompanyFavorite(
                    companyId = row[CompanyFavoritesTable.companyId],
                    createdAt = row[CompanyFavoritesTable.createdAt],
                )
            }

    private fun findVehicleAssignments(userId: Long): List<ExportedVehicleAssignment> =
        VehicleAssignmentsTable
            .join(
                otherTable = VehiclesTable,
                joinType = JoinType.INNER,
                onColumn = VehicleAssignmentsTable.vehicleId,
                otherColumn = VehiclesTable.id,
            )
            .select(
                VehicleAssignmentsTable.id,
                VehicleAssignmentsTable.vehicleId,
                VehiclesTable.companyId,
                VehicleAssignmentsTable.startedAt,
                VehicleAssignmentsTable.endedAt,
                VehicleAssignmentsTable.shiftDurationSeconds,
                VehicleAssignmentsTable.locationSharingConsentedAt,
                VehicleAssignmentsTable.actorCapacity,
            )
            .where { VehicleAssignmentsTable.vendorUserId eq userId }
            .orderBy(VehicleAssignmentsTable.id to SortOrder.ASC)
            .map { row ->
                ExportedVehicleAssignment(
                    id = row[VehicleAssignmentsTable.id].value,
                    vehicleId = row[VehicleAssignmentsTable.vehicleId],
                    companyId = row[VehiclesTable.companyId],
                    startedAt = row[VehicleAssignmentsTable.startedAt],
                    endedAt = row[VehicleAssignmentsTable.endedAt],
                    shiftDurationSeconds = row[VehicleAssignmentsTable.shiftDurationSeconds],
                    sharesLocationWithCustomers =
                        row[VehicleAssignmentsTable.locationSharingConsentedAt] != null,
                    actorCapacity = row[VehicleAssignmentsTable.actorCapacity],
                )
            }

    private fun findConsentRecords(userId: Long): List<ConsentRecord> =
        ConsentRecordsTable
            .select(EXPORTED_CONSENT_COLUMNS)
            .where { ConsentRecordsTable.userId eq userId }
            .orderBy(
                ConsentRecordsTable.occurredAt to SortOrder.ASC,
                ConsentRecordsTable.id to SortOrder.ASC,
            )
            .map { it.toConsentRecord() }

    private fun findPolicyAcknowledgements(userId: Long): List<UserPolicyAcknowledgement> =
        UserPolicyAcknowledgementsTable
            .select(EXPORTED_POLICY_ACK_COLUMNS)
            .where { UserPolicyAcknowledgementsTable.userId eq userId }
            .orderBy(
                UserPolicyAcknowledgementsTable.acknowledgedAt to SortOrder.ASC,
                UserPolicyAcknowledgementsTable.id to SortOrder.ASC,
            )
            .map { it.toUserPolicyAcknowledgement() }

    private fun findDeviceInstallations(userId: Long): List<ExportedDeviceInstallation> =
        DeviceInstallationsTable
            .select(EXPORTED_DEVICE_INSTALLATION_COLUMNS)
            .where { DeviceInstallationsTable.userId eq userId }
            .orderBy(DeviceInstallationsTable.id to SortOrder.ASC)
            .map { row ->
                ExportedDeviceInstallation(
                    id = row[DeviceInstallationsTable.id].value,
                    installationId = row[DeviceInstallationsTable.installationId],
                    platform = row[DeviceInstallationsTable.platform],
                    createdAt = row[DeviceInstallationsTable.createdAt],
                    updatedAt = row[DeviceInstallationsTable.updatedAt],
                    registrationVersion = row[DeviceInstallationsTable.registrationVersion],
                )
            }

    private fun findVehiclePings(userId: Long): List<ExportedVehiclePing> =
        VehiclePingsTable
            .select(
                VehiclePingsTable.vehicleId,
                VehiclePingsTable.sentAt,
            )
            .where { VehiclePingsTable.buyerUserId eq userId }
            .orderBy(
                VehiclePingsTable.sentAt to SortOrder.ASC,
                VehiclePingsTable.vehicleId to SortOrder.ASC,
            )
            .map { row ->
                ExportedVehiclePing(
                    vehicleId = row[VehiclePingsTable.vehicleId],
                    sentAt = row[VehiclePingsTable.sentAt],
                )
            }
}
