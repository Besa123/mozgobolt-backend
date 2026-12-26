/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.routing.dto.response

import com.mozgobolt.feature.company.domain.model.CompanyDataExport
import com.mozgobolt.feature.company.domain.model.CompanyExportDetails
import com.mozgobolt.feature.company.domain.model.CompanyExportMembership
import com.mozgobolt.feature.company.domain.model.CompanyExportShiftSummary
import com.mozgobolt.feature.company.domain.model.CompanyExportVehicle
import kotlinx.serialization.Serializable

@Serializable
data class ExportedCompanyDetailsResponseDto(
    val id: Long,
    val name: String,
    val legalName: String?,
    val registeredSeat: String?,
    val taxNumber: String?,
    val registrationNumber: String?,
    val commercialRegisterNumber: String?,
    val mozgoboltNoticeAttestedAt: String?,
    val createdAt: String,
)

@Serializable
data class ExportedCompanyVehicleResponseDto(
    val id: Long,
    val label: String,
    val licensePlate: String,
    val hasPicture: Boolean,
    val isQuarantined: Boolean,
    val archivedAt: String?,
    val createdAt: String,
)

@Serializable
data class ExportedCompanyMembershipItemResponseDto(
    val userId: Long,
    val role: String,
    val joinedAt: String,
)

@Serializable
data class ExportedCompanyShiftSummaryResponseDto(
    val assignmentId: Long,
    val vehicleId: Long,
    val vendorUserId: Long,
    val actorCapacity: String,
    val startedAt: String,
    val endedAt: String?,
    val shiftDurationSeconds: Long?,
    val sharesLocationWithCustomers: Boolean,
)

@Serializable
data class CompanyDataExportResponseDto(
    val exportedAt: String,
    val dataActNotice: String,
    val company: ExportedCompanyDetailsResponseDto,
    val vehicles: List<ExportedCompanyVehicleResponseDto>,
    val memberships: List<ExportedCompanyMembershipItemResponseDto>,
    val shiftSummaries: List<ExportedCompanyShiftSummaryResponseDto>,
)

fun CompanyDataExport.toResponseDto(): CompanyDataExportResponseDto =
    CompanyDataExportResponseDto(
        exportedAt = exportedAt.toString(),
        dataActNotice = dataActNotice,
        company = company.toResponseDto(),
        vehicles = vehicles.map(CompanyExportVehicle::toResponseDto),
        memberships = memberships.map(CompanyExportMembership::toResponseDto),
        shiftSummaries = shiftSummaries.map(CompanyExportShiftSummary::toResponseDto),
    )

private fun CompanyExportDetails.toResponseDto(): ExportedCompanyDetailsResponseDto =
    ExportedCompanyDetailsResponseDto(
        id = id,
        name = name,
        legalName = legalName,
        registeredSeat = registeredSeat,
        taxNumber = taxNumber,
        registrationNumber = registrationNumber,
        commercialRegisterNumber = commercialRegisterNumber,
        mozgoboltNoticeAttestedAt = mozgoboltNoticeAttestedAt?.toString(),
        createdAt = createdAt.toString(),
    )

private fun CompanyExportVehicle.toResponseDto(): ExportedCompanyVehicleResponseDto =
    ExportedCompanyVehicleResponseDto(
        id = id,
        label = label,
        licensePlate = licensePlate,
        hasPicture = hasPicture,
        isQuarantined = isQuarantined,
        archivedAt = archivedAt?.toString(),
        createdAt = createdAt.toString(),
    )

private fun CompanyExportMembership.toResponseDto(): ExportedCompanyMembershipItemResponseDto =
    ExportedCompanyMembershipItemResponseDto(
        userId = userId,
        role = role.name,
        joinedAt = joinedAt.toString(),
    )

private fun CompanyExportShiftSummary.toResponseDto(): ExportedCompanyShiftSummaryResponseDto =
    ExportedCompanyShiftSummaryResponseDto(
        assignmentId = assignmentId,
        vehicleId = vehicleId,
        vendorUserId = vendorUserId,
        actorCapacity = actorCapacity.name,
        startedAt = startedAt.toString(),
        endedAt = endedAt?.toString(),
        shiftDurationSeconds = shiftDurationSeconds,
        sharesLocationWithCustomers = sharesLocationWithCustomers,
    )
