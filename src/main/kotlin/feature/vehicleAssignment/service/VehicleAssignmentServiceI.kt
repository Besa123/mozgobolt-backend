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
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.NoOpLegalHoldChecker
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicleAssignment.domain.TrackingNoticeComplianceChecker
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentSessionTerminator
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentTelemetryPort
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleShiftPauseService
import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.TelemetrySequenceReservation
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentPauseInterval
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationRepository
import java.time.Instant

@Suppress("LongParameterList") // Explicit ports for one transactional vehicle-assignment boundary.
class VehicleAssignmentServiceI(
    private val vehicleAssignmentRepository: VehicleAssignmentRepository,
    private val companyRepository: CompanyRepository,
    private val vehicleRepository: VehicleRepository,
    private val membershipRepository: CompanyMembershipRepository,
    private val syncService: SyncService,
    private val hub: VehicleLocationHub,
    private val tx: TransactionalRunner,
    private val vehicleLocationRepository: VehicleLocationRepository,
    private val vehicleLocationHistoryOutboxRepository: VehicleLocationHistoryOutboxRepository,
    private val trackingNoticeChecker: TrackingNoticeComplianceChecker =
        TrackingNoticeComplianceChecker { _, _ -> true },
    private val legalHoldChecker: LegalHoldChecker = NoOpLegalHoldChecker,
) : VehicleAssignmentService,
    VehicleAssignmentSessionTerminator,
    VehicleAssignmentTelemetryPort,
    VehicleShiftPauseService {
    private val assignmentLinker =
        VehicleAssignmentLinker(
            assignmentRepository = vehicleAssignmentRepository,
            companyRepository = companyRepository,
            vehicleRepository = vehicleRepository,
            membershipRepository = membershipRepository,
            syncService = syncService,
            tx = tx,
            trackingNoticeChecker = trackingNoticeChecker,
        )

    private val sessionSupport =
        VehicleAssignmentSessionSupport(
            vehicleAssignmentRepository = vehicleAssignmentRepository,
            companyRepository = companyRepository,
            vehicleRepository = vehicleRepository,
            membershipRepository = membershipRepository,
        )

    override suspend fun link(
        vendorUserId: Long,
        vehicleId: Long,
        sessionFamilyId: String,
        shareLocationWithCustomers: Boolean,
        expectedCurrentAssignmentId: Long?,
        actorCapacity: DriverActorCapacity,
        driverContactSharingEnabled: Boolean,
    ): AppResult<VehicleAssignment, VehicleAssignmentError> {
        val result =
            assignmentLinker.link(
                vendorUserId = vendorUserId,
                vehicleId = vehicleId,
                sessionFamilyId = sessionFamilyId,
                expectedCurrentAssignmentId = expectedCurrentAssignmentId,
                options =
                    LinkShiftOptions(
                        shareLocationWithCustomers = shareLocationWithCustomers,
                        actorCapacity = actorCapacity,
                        isDriverContactSharingEnabled = driverContactSharingEnabled,
                    ),
            )
        if (result.result is AppResult.Success) {
            result.endedPreviousAssignment?.let { notifyEndedAssignments(listOf(it)) }
        }
        return result.result
    }

    override suspend fun pauseActiveAssignment(
        vendorUserId: Long,
    ): AppResult<VehicleAssignment, VehicleAssignmentError> {
        val (result, pausedAssignment) =
            tx.transactional {
                val (vehicle, active) =
                    sessionSupport.stableAssignmentAndVehicleForEnd(vendorUserId, sessionFamilyId = null)
                        ?: return@transactional AppResult.Error(VehicleAssignmentError.NO_ACTIVE_ASSIGNMENT) to null
                if (active.trackingPaused) {
                    return@transactional AppResult.Error(VehicleAssignmentError.ALREADY_PAUSED) to null
                }

                val now = vehicleAssignmentRepository.currentDatabaseTime()
                val paused =
                    vehicleAssignmentRepository.pauseActiveAssignment(
                        assignmentId = active.id,
                        companyId = vehicle.companyId,
                        pausedAt = now,
                    ) ?: return@transactional AppResult.Error(VehicleAssignmentError.ALREADY_PAUSED) to null
                syncService.recordChanges(sessionSupport.assignmentSyncChanges(vehicle.companyId, paused))
                AppResult.Success(paused) to paused
            }
        pausedAssignment?.let { hub.markOffline(it.vehicleId, it.id) }
        return result
    }

    override suspend fun resumeActiveAssignment(
        vendorUserId: Long,
    ): AppResult<VehicleAssignment, VehicleAssignmentError> {
        val (result, resumedAssignment) =
            tx.transactional {
                val (vehicle, active) =
                    sessionSupport.stableAssignmentAndVehicleForEnd(vendorUserId, sessionFamilyId = null)
                        ?: return@transactional AppResult.Error(VehicleAssignmentError.NO_ACTIVE_ASSIGNMENT) to null
                if (!active.trackingPaused) {
                    return@transactional AppResult.Error(VehicleAssignmentError.NOT_PAUSED) to null
                }

                val now = vehicleAssignmentRepository.currentDatabaseTime()
                val resumed =
                    vehicleAssignmentRepository.resumeActiveAssignment(
                        assignmentId = active.id,
                        resumedAt = now,
                    ) ?: return@transactional AppResult.Error(VehicleAssignmentError.NOT_PAUSED) to null
                syncService.recordChanges(sessionSupport.assignmentSyncChanges(vehicle.companyId, resumed))
                AppResult.Success(resumed) to resumed
            }
        resumedAssignment?.let { hub.resumeAssignment(it.vehicleId, it.id) }
        return result
    }

    override suspend fun findPauseIntervals(assignmentId: Long): List<VehicleAssignmentPauseInterval> =
        tx.transactional { vehicleAssignmentRepository.findPauseIntervals(assignmentId) }

    override suspend fun deleteLocationHistory(
        vendorUserId: Long,
        assignmentId: Long,
    ): AppResult<Unit, VehicleAssignmentError> =
        tx.transactional {
            setSystemRlsScopeInCurrentTransaction()
            val assignment = vehicleAssignmentRepository.findById(assignmentId)
            when {
                assignment == null || assignment.vendorUserId != vendorUserId -> {
                    AppResult.Error(VehicleAssignmentError.ASSIGNMENT_NOT_FOUND)
                }

                hasActiveLegalHoldForHistory(vendorUserId, assignment) -> {
                    AppResult.Error(VehicleAssignmentError.LEGAL_HOLD_ACTIVE)
                }

                else -> {
                    vehicleLocationRepository.deleteByAssignmentId(assignmentId)
                    vehicleLocationHistoryOutboxRepository.deleteByAssignmentId(assignmentId)
                    AppResult.Success(Unit)
                }
            }
        }

    private suspend fun hasActiveLegalHoldForHistory(
        vendorUserId: Long,
        assignment: VehicleAssignment,
    ): Boolean {
        if (legalHoldChecker.hasActiveHoldForUser(vendorUserId)) return true
        if (legalHoldChecker.hasActiveHoldForVehicle(assignment.vehicleId)) return true
        val vehicle = vehicleRepository.findById(assignment.vehicleId)
        return vehicle != null && legalHoldChecker.hasActiveHoldForCompany(vehicle.companyId)
    }

    override suspend fun unlink(
        vendorUserId: Long,
        vehicleId: Long,
    ): AppResult<Unit, VehicleAssignmentError> {
        val (result, endedAssignment) =
            tx.transactional {
                val (vehicle, active) =
                    sessionSupport.loadUnlinkTarget(vendorUserId, vehicleId)
                        ?: return@transactional AppResult.Error(VehicleAssignmentError.NOT_LINKED) to null

                val endedAt = vehicleAssignmentRepository.currentDatabaseTime()
                val endedAssignment =
                    sessionSupport.endAssignmentIfActive(active, endedAt)
                        ?: return@transactional AppResult.Error(VehicleAssignmentError.NOT_LINKED) to null
                syncService.recordChanges(sessionSupport.assignmentSyncChanges(vehicle.companyId, endedAssignment))

                AppResult.Success(Unit) to endedAssignment
            }
        endedAssignment?.let { notifyEndedAssignments(listOf(it)) }
        return result
    }

    override suspend fun endActiveAssignment(
        adminUserId: Long,
        vehicleId: Long,
    ): AppResult<Unit, VehicleAssignmentError> {
        val (result, endedAssignment) =
            tx.transactional {
                val vehicle =
                    when (val locked = lockVehicleForAdminEndAssignment(adminUserId, vehicleId)) {
                        is AppResult.Error -> return@transactional locked to null
                        is AppResult.Success -> locked.data
                    }
                val active =
                    vehicleAssignmentRepository.findActiveForVehicle(vehicleId)
                        ?: return@transactional AppResult.Error(VehicleAssignmentError.NO_ACTIVE_ASSIGNMENT) to null

                val endedAt = vehicleAssignmentRepository.currentDatabaseTime()
                val endedAssignment = sessionSupport.endAssignmentIfActive(active, endedAt)
                if (endedAssignment == null) {
                    AppResult.Error(VehicleAssignmentError.NO_ACTIVE_ASSIGNMENT) to null
                } else {
                    syncService.recordChanges(sessionSupport.assignmentSyncChanges(vehicle.companyId, endedAssignment))
                    AppResult.Success(Unit) to endedAssignment
                }
            }
        endedAssignment?.let { notifyEndedAssignments(listOf(it)) }
        return result
    }

    private suspend fun lockVehicleForAdminEndAssignment(
        adminUserId: Long,
        vehicleId: Long,
    ): AppResult<Vehicle, VehicleAssignmentError> {
        setSystemRlsScopeInCurrentTransaction()
        val initialVehicle =
            vehicleRepository.findById(vehicleId)
                ?: return AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND)

        setTenantCompanyIdInCurrentTransaction(initialVehicle.companyId)
        val vehicle =
            companyRepository
                .findByIdForUpdate(initialVehicle.companyId)
                ?.let { vehicleRepository.findByIdForUpdate(vehicleId) }
        if (vehicle == null || vehicle.companyId != initialVehicle.companyId) {
            return AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND)
        }

        // Non-members receive VEHICLE_NOT_FOUND so cross-tenant vehicle IDs cannot be enumerated;
        // members without admin privileges still receive NOT_ADMIN.
        return when (membershipRepository.requireAdminMembership(vehicle.companyId, adminUserId)) {
            MembershipCheck.NotAMember -> AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND)
            MembershipCheck.NotAdmin -> AppResult.Error(VehicleAssignmentError.NOT_ADMIN)
            is MembershipCheck.Admin -> AppResult.Success(vehicle)
        }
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

            sessionSupport.endAssignmentIfActive(active, vehicleAssignmentRepository.currentDatabaseTime())
        }

    override suspend fun endAllActiveAssignmentsForCompany(companyId: Long): List<VehicleAssignment> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            if (companyRepository.findByIdForUpdate(companyId) == null) return@transactional emptyList()

            val activeAssignments =
                vehicleAssignmentRepository
                    .findActiveForCompany(companyId)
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
        return sessionSupport.endAssignmentIfActive(active, endedAt)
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

    override suspend fun findActiveForVehicles(vehicleIds: Collection<Long>): Map<Long, VehicleAssignment> {
        if (vehicleIds.isEmpty()) return emptyMap()
        return tx.transactional { vehicleAssignmentRepository.findActiveForVehicles(vehicleIds) }
    }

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
                sessionSupport.stableAssignmentAndVehicleForEnd(vendorUserId, sessionFamilyId)
                    ?: return@transactional null

            val endedAt = vehicleAssignmentRepository.currentDatabaseTime()
            val ended = sessionSupport.endAssignmentIfActive(active, endedAt) ?: return@transactional null

            syncService.recordChanges(sessionSupport.assignmentSyncChanges(vehicle.companyId, ended))
            ended
        }
}
