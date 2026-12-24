/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.company.domain.MembershipCheck
import com.mozgobolt.feature.company.domain.requireAdminMembership
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentSessionTerminator
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentTelemetryPort
import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.TelemetrySequenceReservation
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import java.time.Instant

class VehicleAssignmentServiceI(
    private val vehicleAssignmentRepository: VehicleAssignmentRepository,
    private val companyRepository: CompanyRepository,
    private val vehicleRepository: VehicleRepository,
    private val membershipRepository: CompanyMembershipRepository,
    private val syncService: SyncService,
    private val hub: VehicleLocationHub,
    private val tx: TransactionalRunner,
) : VehicleAssignmentService,
    VehicleAssignmentSessionTerminator,
    VehicleAssignmentTelemetryPort {
    private val assignmentLinker =
        VehicleAssignmentLinker(
            assignmentRepository = vehicleAssignmentRepository,
            companyRepository = companyRepository,
            vehicleRepository = vehicleRepository,
            membershipRepository = membershipRepository,
            syncService = syncService,
            tx = tx,
        )

    override suspend fun link(
        vendorUserId: Long,
        vehicleId: Long,
        sessionFamilyId: String,
        shareLocationWithCustomers: Boolean,
        expectedCurrentAssignmentId: Long?,
    ): AppResult<VehicleAssignment, VehicleAssignmentError> {
        val result =
            assignmentLinker.link(
                vendorUserId = vendorUserId,
                vehicleId = vehicleId,
                sessionFamilyId = sessionFamilyId,
                shareLocationWithCustomers = shareLocationWithCustomers,
                expectedCurrentAssignmentId = expectedCurrentAssignmentId,
            )
        if (result.result is AppResult.Success) {
            result.endedPreviousAssignment?.let { notifyEndedAssignments(listOf(it)) }
        }
        return result.result
    }

    override suspend fun unlink(
        vendorUserId: Long,
        vehicleId: Long,
    ): AppResult<Unit, VehicleAssignmentError> {
        val (result, endedAssignment) =
            tx.transactional {
                val (vehicle, active) =
                    loadUnlinkTarget(vendorUserId, vehicleId)
                        ?: return@transactional AppResult.Error(VehicleAssignmentError.NOT_LINKED) to null

                val endedAt = vehicleAssignmentRepository.currentDatabaseTime()
                val endedAssignment =
                    endAssignmentIfActive(active, endedAt)
                        ?: return@transactional AppResult.Error(VehicleAssignmentError.NOT_LINKED) to null
                syncService.recordChanges(assignmentSyncChanges(vehicle.companyId, endedAssignment))

                AppResult.Success(Unit) to endedAssignment
            }
        endedAssignment?.let { notifyEndedAssignments(listOf(it)) }
        return result
    }

    private suspend fun loadUnlinkTarget(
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

    @Suppress("ReturnCount")
    override suspend fun endActiveAssignment(
        adminUserId: Long,
        vehicleId: Long,
    ): AppResult<Unit, VehicleAssignmentError> {
        val (result, endedAssignment) =
            tx.transactional {
                setSystemRlsScopeInCurrentTransaction()
                val initialVehicle =
                    vehicleRepository.findById(vehicleId)
                        ?: return@transactional AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND) to null

                setTenantCompanyIdInCurrentTransaction(initialVehicle.companyId)
                if (companyRepository.findByIdForUpdate(initialVehicle.companyId) == null) {
                    return@transactional AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND) to null
                }
                val vehicle =
                    vehicleRepository.findByIdForUpdate(vehicleId)
                        ?: return@transactional AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND) to null
                if (vehicle.companyId != initialVehicle.companyId) {
                    return@transactional AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND) to null
                }

                // Non-members receive VEHICLE_NOT_FOUND so cross-tenant vehicle IDs cannot be enumerated;
                // members without admin privileges still receive NOT_ADMIN.
                when (membershipRepository.requireAdminMembership(vehicle.companyId, adminUserId)) {
                    MembershipCheck.NotAMember -> {
                        return@transactional AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND) to null
                    }

                    MembershipCheck.NotAdmin -> {
                        return@transactional AppResult.Error(VehicleAssignmentError.NOT_ADMIN) to null
                    }

                    is MembershipCheck.Admin -> {}
                }

                val active =
                    vehicleAssignmentRepository.findActiveForVehicle(vehicleId)
                        ?: return@transactional AppResult.Error(VehicleAssignmentError.NO_ACTIVE_ASSIGNMENT) to null

                val endedAt = vehicleAssignmentRepository.currentDatabaseTime()
                val endedAssignment =
                    endAssignmentIfActive(active, endedAt)
                        ?: return@transactional AppResult.Error(VehicleAssignmentError.NO_ACTIVE_ASSIGNMENT) to null
                syncService.recordChanges(assignmentSyncChanges(vehicle.companyId, endedAssignment))

                AppResult.Success(Unit) to endedAssignment
            }
        endedAssignment?.let { notifyEndedAssignments(listOf(it)) }
        return result
    }

    override suspend fun endActiveAssignmentForVendorInCompany(
        vendorUserId: Long,
        companyId: Long,
    ): VehicleAssignment? =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            if (companyRepository.findByIdForUpdate(companyId) == null) return@transactional null

            // A vendor can only ever have ONE active assignment at a time, globally (the DB's
            // partial unique index on vendor_user_id) — so there's at most one to check, and it
            // only matters here if it happens to be for a vehicle owned by *this* company.
            val active = vehicleAssignmentRepository.findActiveForVendor(vendorUserId) ?: return@transactional null
            val vehicle = vehicleRepository.findByIdForUpdate(active.vehicleId)
            if (vehicle?.companyId != companyId) return@transactional null
            val current = vehicleAssignmentRepository.findActiveForVendor(vendorUserId)
            if (current?.id != active.id) return@transactional null

            endAssignmentIfActive(active, vehicleAssignmentRepository.currentDatabaseTime())
        }

    override suspend fun endAllActiveAssignmentsForCompany(companyId: Long): List<VehicleAssignment> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            if (companyRepository.findByIdForUpdate(companyId) == null) return@transactional emptyList()

            val activeAssignments =
                vehicleAssignmentRepository
                    .findAllForCompany(companyId)
                    .filter(VehicleAssignment::isActive)
                    .sortedBy(VehicleAssignment::vehicleId)
            if (activeAssignments.isEmpty()) return@transactional emptyList()
            val endedAt = vehicleAssignmentRepository.currentDatabaseTime()
            activeAssignments.mapNotNull { candidate ->
                endCompanyAssignmentIfStillActive(candidate, companyId, endedAt)
            }
        }

    private suspend fun endCompanyAssignmentIfStillActive(
        candidate: VehicleAssignment,
        companyId: Long,
        endedAt: Instant,
    ): VehicleAssignment? {
        val vehicle = vehicleRepository.findByIdForUpdate(candidate.vehicleId)
        if (vehicle == null || vehicle.companyId != companyId) return null
        val active = vehicleAssignmentRepository.findActiveForVehicle(vehicle.id)
        if (active == null || active.id != candidate.id) return null
        return endAssignmentIfActive(active, endedAt)
    }

    override suspend fun findAllForCompany(companyId: Long): List<VehicleAssignment> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            vehicleAssignmentRepository.findAllForCompany(companyId)
        }

    override suspend fun findActiveForCompany(companyId: Long): List<VehicleAssignment> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            vehicleAssignmentRepository.findActiveForCompany(companyId)
        }

    override fun notifyEndedAssignments(assignments: List<VehicleAssignment>) {
        assignments.distinctBy(VehicleAssignment::id).forEach { assignment ->
            hub.markOffline(assignment.vehicleId, assignment.id)
        }
    }

    private suspend fun endAssignmentIfActive(
        assignment: VehicleAssignment,
        endedAt: Instant,
    ): VehicleAssignment? {
        if (!vehicleAssignmentRepository.endAssignment(assignment.id, endedAt)) return null
        return assignment.copy(endedAt = endedAt)
    }

    override suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment? =
        tx.transactional { vehicleAssignmentRepository.findActiveForVendor(vendorUserId) }

    override suspend fun findActiveDetailsForVendor(
        vendorUserId: Long,
        sessionFamilyId: String?,
    ): ActiveVehicleAssignment? =
        tx.transactional {
            setSystemRlsScopeInCurrentTransaction()
            val active = vehicleAssignmentRepository.findActiveForVendor(vendorUserId) ?: return@transactional null
            vehicleAssignmentRepository
                .findActiveDetailsForVendor(vendorUserId)
                ?.copy(
                    canSubmitTelemetry =
                        sessionFamilyId != null &&
                            (active.sessionFamilyId == null || active.sessionFamilyId == sessionFamilyId),
                )
        }

    override suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment? =
        tx.transactional { vehicleAssignmentRepository.findActiveForVehicle(vehicleId) }

    override suspend fun recordTelemetryReceived(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
        receivedAt: Instant,
    ): Boolean =
        tx.transactional {
            vehicleAssignmentRepository.recordTelemetryReceived(
                assignmentId = assignmentId,
                vendorUserId = vendorUserId,
                sessionFamilyId = sessionFamilyId,
                receivedAt = receivedAt,
            )
        }

    override suspend fun lockActiveAssignmentForTelemetry(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
    ): Boolean =
        tx.transactional {
            vehicleAssignmentRepository.lockActiveAssignmentForTelemetry(
                assignmentId = assignmentId,
                vendorUserId = vendorUserId,
                sessionFamilyId = sessionFamilyId,
            )
        }

    override suspend fun reserveTelemetrySequences(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
        pointCount: Int,
    ): TelemetrySequenceReservation? =
        tx.transactional {
            vehicleAssignmentRepository.reserveTelemetrySequences(
                assignmentId = assignmentId,
                vendorUserId = vendorUserId,
                sessionFamilyId = sessionFamilyId,
                pointCount = pointCount,
            )
        }

    override suspend fun endActiveAssignmentForVendor(vendorUserId: Long): VehicleAssignment? =
        endActiveAssignmentForVendorWithinSession(vendorUserId, sessionFamilyId = null)

    override suspend fun endActiveAssignmentForSession(
        vendorUserId: Long,
        sessionFamilyId: String,
    ): VehicleAssignment? = endActiveAssignmentForVendorWithinSession(vendorUserId, sessionFamilyId)

    private suspend fun endActiveAssignmentForVendorWithinSession(
        vendorUserId: Long,
        sessionFamilyId: String?,
    ): VehicleAssignment? =
        tx.transactional {
            val (vehicle, active) =
                stableAssignmentAndVehicleForEnd(vendorUserId, sessionFamilyId)
                    ?: return@transactional null

            val endedAt = vehicleAssignmentRepository.currentDatabaseTime()
            if (!vehicleAssignmentRepository.endAssignment(active.id, endedAt)) return@transactional null

            syncService.recordChanges(assignmentSyncChanges(vehicle.companyId, active))
            active.copy(endedAt = endedAt)
        }

    private suspend fun stableAssignmentAndVehicleForEnd(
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

    private suspend fun assignmentSyncChanges(
        companyId: Long,
        assignment: VehicleAssignment,
    ): List<SyncChange> =
        SyncChange.forUsers(
            userIds = membershipRepository.findUserIdsForCompany(companyId) + assignment.vendorUserId,
            entityType = SyncEntityType.VEHICLE_ASSIGNMENT,
            entityId = assignment.id,
            operation = SyncOperation.UPSERT,
        )
}
