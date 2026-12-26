/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.data.repository

import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.feature.company.data.database.CompaniesTable
import com.mozgobolt.feature.company.data.database.CompanyMembershipsTable
import com.mozgobolt.feature.company.domain.CompanyExportRepository
import com.mozgobolt.feature.company.domain.model.CompanyDataExportSnapshot
import com.mozgobolt.feature.company.domain.model.CompanyExportDetails
import com.mozgobolt.feature.company.domain.model.CompanyExportMembership
import com.mozgobolt.feature.company.domain.model.CompanyExportShiftSummary
import com.mozgobolt.feature.company.domain.model.CompanyExportVehicle
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select

class CompanyExportRepositoryI : CompanyExportRepository {
    override suspend fun findCompanyExportSnapshot(companyId: Long): CompanyDataExportSnapshot? {
        setTenantCompanyIdInCurrentTransaction(companyId)
        val company = findCompanyDetails(companyId) ?: return null
        return CompanyDataExportSnapshot(
            company = company,
            vehicles = findVehicles(companyId),
            memberships = findMemberships(companyId),
            shiftSummaries = findShiftSummaries(companyId),
        )
    }

    private fun findCompanyDetails(companyId: Long): CompanyExportDetails? =
        CompaniesTable
            .select(
                CompaniesTable.id,
                CompaniesTable.name,
                CompaniesTable.legalName,
                CompaniesTable.registeredSeat,
                CompaniesTable.taxNumber,
                CompaniesTable.registrationNumber,
                CompaniesTable.commercialRegisterNumber,
                CompaniesTable.mozgoboltNoticeAttestedAt,
                CompaniesTable.createdAt,
            )
            .where { CompaniesTable.id eq companyId }
            .singleOrNull()
            ?.let { row ->
                CompanyExportDetails(
                    id = row[CompaniesTable.id].value,
                    name = row[CompaniesTable.name],
                    legalName = row[CompaniesTable.legalName],
                    registeredSeat = row[CompaniesTable.registeredSeat],
                    taxNumber = row[CompaniesTable.taxNumber],
                    registrationNumber = row[CompaniesTable.registrationNumber],
                    commercialRegisterNumber = row[CompaniesTable.commercialRegisterNumber],
                    mozgoboltNoticeAttestedAt = row[CompaniesTable.mozgoboltNoticeAttestedAt],
                    createdAt = row[CompaniesTable.createdAt],
                )
            }

    private fun findVehicles(companyId: Long): List<CompanyExportVehicle> =
        VehiclesTable
            .select(
                VehiclesTable.id,
                VehiclesTable.label,
                VehiclesTable.licensePlate,
                VehiclesTable.pictureUrl,
                VehiclesTable.pictureStorageKey,
                VehiclesTable.quarantinedAt,
                VehiclesTable.archivedAt,
                VehiclesTable.createdAt,
            )
            .where { VehiclesTable.companyId eq companyId }
            .orderBy(VehiclesTable.id to SortOrder.ASC)
            .map { row ->
                CompanyExportVehicle(
                    id = row[VehiclesTable.id].value,
                    label = row[VehiclesTable.label],
                    licensePlate = row[VehiclesTable.licensePlate],
                    hasPicture =
                        row[VehiclesTable.pictureUrl] != null ||
                            row[VehiclesTable.pictureStorageKey] != null,
                    isQuarantined = row[VehiclesTable.quarantinedAt] != null,
                    archivedAt = row[VehiclesTable.archivedAt],
                    createdAt = row[VehiclesTable.createdAt],
                )
            }

    private fun findMemberships(companyId: Long): List<CompanyExportMembership> =
        CompanyMembershipsTable
            .select(
                CompanyMembershipsTable.userId,
                CompanyMembershipsTable.role,
                CompanyMembershipsTable.joinedAt,
            )
            .where { CompanyMembershipsTable.companyId eq companyId }
            .orderBy(
                CompanyMembershipsTable.joinedAt to SortOrder.ASC,
                CompanyMembershipsTable.id to SortOrder.ASC,
            )
            .map { row ->
                CompanyExportMembership(
                    userId = row[CompanyMembershipsTable.userId],
                    role = row[CompanyMembershipsTable.role],
                    joinedAt = row[CompanyMembershipsTable.joinedAt],
                )
            }

    private fun findShiftSummaries(companyId: Long): List<CompanyExportShiftSummary> =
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
                VehicleAssignmentsTable.vendorUserId,
                VehicleAssignmentsTable.actorCapacity,
                VehicleAssignmentsTable.startedAt,
                VehicleAssignmentsTable.endedAt,
                VehicleAssignmentsTable.shiftDurationSeconds,
                VehicleAssignmentsTable.locationSharingConsentedAt,
            )
            .where { VehiclesTable.companyId eq companyId }
            .orderBy(VehicleAssignmentsTable.id to SortOrder.ASC)
            .map { row ->
                CompanyExportShiftSummary(
                    assignmentId = row[VehicleAssignmentsTable.id].value,
                    vehicleId = row[VehicleAssignmentsTable.vehicleId],
                    vendorUserId = row[VehicleAssignmentsTable.vendorUserId],
                    actorCapacity = row[VehicleAssignmentsTable.actorCapacity],
                    startedAt = row[VehicleAssignmentsTable.startedAt],
                    endedAt = row[VehicleAssignmentsTable.endedAt],
                    shiftDurationSeconds = row[VehicleAssignmentsTable.shiftDurationSeconds],
                    sharesLocationWithCustomers =
                        row[VehicleAssignmentsTable.locationSharingConsentedAt] != null,
                )
            }
}
