/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.domain.model

import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import java.time.Instant

/** Statutory EU Data Act Chapter VI zero-fee portability notice included in B2B SaaS exports. */
const val EU_DATA_ACT_PORTABILITY_NOTICE =
    "EU Data Act (EU) 2023/2854 Ch. VI B2B SaaS portability export — zero switching/egress fee"

data class CompanyExportDetails(
    val id: Long,
    val name: String,
    val legalName: String? = null,
    val registeredSeat: String? = null,
    val taxNumber: String? = null,
    val registrationNumber: String? = null,
    val commercialRegisterNumber: String? = null,
    val mozgoboltNoticeAttestedAt: Instant? = null,
    val createdAt: Instant,
)

data class CompanyExportVehicle(
    val id: Long,
    val label: String,
    val licensePlate: String,
    val hasPicture: Boolean,
    val isQuarantined: Boolean,
    val archivedAt: Instant? = null,
    val createdAt: Instant,
)

data class CompanyExportMembership(
    val userId: Long,
    val role: CompanyRole,
    val joinedAt: Instant,
)

data class CompanyExportShiftSummary(
    val assignmentId: Long,
    val vehicleId: Long,
    val vendorUserId: Long,
    val actorCapacity: DriverActorCapacity,
    val startedAt: Instant,
    val endedAt: Instant? = null,
    val shiftDurationSeconds: Long? = null,
    val sharesLocationWithCustomers: Boolean,
)

data class CompanyDataExportSnapshot(
    val company: CompanyExportDetails,
    val vehicles: List<CompanyExportVehicle>,
    val memberships: List<CompanyExportMembership>,
    val shiftSummaries: List<CompanyExportShiftSummary>,
)

data class CompanyDataExport(
    val exportedAt: Instant,
    val dataActNotice: String,
    val company: CompanyExportDetails,
    val vehicles: List<CompanyExportVehicle>,
    val memberships: List<CompanyExportMembership>,
    val shiftSummaries: List<CompanyExportShiftSummary>,
)
