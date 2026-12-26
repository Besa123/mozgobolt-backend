/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.service

import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import java.time.Instant

internal class VehicleAssignmentSessionSupport(
    private val vehicleAssignmentRepository: VehicleAssignmentRepository,
    private val companyRepository: CompanyRepository,
    private val vehicleRepository: VehicleRepository,
    private val membershipRepository: CompanyMembershipRepository,
) {
    suspend fun loadUnlinkTarget(
        vendorUserId: Long,
        vehicleId: Long,
    ): Pair<Vehicle, VehicleAssignment>? {
        val initial =
            vehicleAssignmentRepository
                .findActiveForVendor(vendorUserId)
                ?.takeIf { it.vehicleId == vehicleId }
                ?: return null
        setSystemRlsScopeInCurrentTransaction()
        val initialVehicle = vehicleRepository.findById(initial.vehicleId) ?: return null
        setTenantCompanyIdInCurrentTransaction(initialVehicle.companyId)
        val active =
            companyRepository.findByIdForUpdate(initialVehicle.companyId)?.let {
                vehicleAssignmentRepository.findActiveForVendor(vendorUserId)?.takeIf { it.id == initial.id }
            }
        val vehicle =
            active?.let { currentActive ->
                vehicleRepository
                    .findByIdForUpdate(currentActive.vehicleId)
                    ?.takeIf { it.companyId == initialVehicle.companyId }
            }
        return vehicle?.let { it to checkNotNull(active) }
    }

    suspend fun stableAssignmentAndVehicleForEnd(
        vendorUserId: Long,
        sessionFamilyId: String?,
    ): Pair<Vehicle, VehicleAssignment>? {
        val initial =
            vehicleAssignmentRepository
                .findActiveForVendor(vendorUserId)
                ?.takeIf { !isSessionMismatch(sessionFamilyId, it.sessionFamilyId) }
                ?: return null
        setSystemRlsScopeInCurrentTransaction()
        val initialVehicle = vehicleRepository.findById(initial.vehicleId) ?: return null
        setTenantCompanyIdInCurrentTransaction(initialVehicle.companyId)
        val vehicle =
            companyRepository.findByIdForUpdate(initialVehicle.companyId)?.let {
                vehicleRepository
                    .findByIdForUpdate(initial.vehicleId)
                    ?.takeIf { it.companyId == initialVehicle.companyId }
            }
        val active =
            vehicle?.let { currentVehicle ->
                vehicleAssignmentRepository.findActiveForVendor(vendorUserId)?.takeIf { candidate ->
                    matchesExpectedAssignment(
                        candidate = candidate,
                        initial = initial,
                        vehicle = currentVehicle,
                        sessionFamilyId = sessionFamilyId,
                    )
                }
            }
        return active?.let { checkNotNull(vehicle) to it }
    }

    suspend fun endAssignmentIfActive(
        assignment: VehicleAssignment,
        endedAt: Instant,
    ): VehicleAssignment? {
        val pauseIntervals = vehicleAssignmentRepository.findPauseIntervals(assignment.id)
        val shiftDurationSeconds = computeShiftDurationSeconds(assignment.startedAt, endedAt, pauseIntervals)
        if (!vehicleAssignmentRepository.endAssignment(assignment.id, endedAt, shiftDurationSeconds)) return null
        return assignment.copy(endedAt = endedAt, shiftDurationSeconds = shiftDurationSeconds)
    }

    suspend fun assignmentSyncChanges(
        companyId: Long,
        assignment: VehicleAssignment,
    ): List<SyncChange> =
        SyncChange.forUsers(
            userIds =
                (
                    membershipRepository.findUserIdsForCompany(companyId, CompanyRole.ADMIN) +
                        assignment.vendorUserId
                ).distinct(),
            entityType = SyncEntityType.VEHICLE_ASSIGNMENT,
            entityId = assignment.id,
            operation = SyncOperation.UPSERT,
        )

    private fun matchesExpectedAssignment(
        candidate: VehicleAssignment,
        initial: VehicleAssignment,
        vehicle: Vehicle,
        sessionFamilyId: String?,
    ): Boolean =
        candidate.id == initial.id &&
            candidate.vehicleId == vehicle.id &&
            !isSessionMismatch(sessionFamilyId, candidate.sessionFamilyId)

    private fun isSessionMismatch(
        expectedSessionFamilyId: String?,
        actualSessionFamilyId: String?,
    ): Boolean = expectedSessionFamilyId != null && actualSessionFamilyId != expectedSessionFamilyId
}
