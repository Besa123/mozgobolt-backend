/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.service

import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicleAssignment.domain.TrackingNoticeComplianceChecker
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentConstraints
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError

internal data class VehicleLinkResult(
    val result: AppResult<VehicleAssignment, VehicleAssignmentError>,
    val endedPreviousAssignment: VehicleAssignment?,
)

internal data class LinkShiftOptions(
    val shareLocationWithCustomers: Boolean,
    val actorCapacity: DriverActorCapacity,
    val isDriverContactSharingEnabled: Boolean,
)

private data class LinkStartContext(
    val vehicle: Vehicle,
    val previousAssignment: VehicleAssignment?,
    val previousAssignmentRecipients: Set<Long>,
    val targetAssignmentRecipients: Set<Long>,
)

private sealed interface LinkPreparation {
    data class Ready(
        val context: LinkStartContext,
    ) : LinkPreparation

    data class Finished(
        val result: AppResult<VehicleAssignment, VehicleAssignmentError>,
    ) : LinkPreparation
}

private typealias LinkTransactionOutcome =
    TransactionOutcome<Pair<AppResult<VehicleAssignment, VehicleAssignmentError>, VehicleAssignment?>>

internal class VehicleAssignmentLinker(
    private val assignmentRepository: VehicleAssignmentRepository,
    private val companyRepository: CompanyRepository,
    private val vehicleRepository: VehicleRepository,
    private val membershipRepository: CompanyMembershipRepository,
    private val syncService: SyncService,
    private val tx: TransactionalRunner,
    private val trackingNoticeChecker: TrackingNoticeComplianceChecker =
        TrackingNoticeComplianceChecker { _, _ -> true },
) {
    suspend fun link(
        vendorUserId: Long,
        vehicleId: Long,
        sessionFamilyId: String,
        expectedCurrentAssignmentId: Long?,
        options: LinkShiftOptions,
    ): VehicleLinkResult {
        require(
            sessionFamilyId.isNotBlank() &&
                sessionFamilyId.length <= VehicleAssignmentConstraints.SESSION_FAMILY_ID_MAX_LENGTH,
        ) {
            "Authenticated session family id must be nonblank and fit the persisted column"
        }

        val (result, endedPreviousAssignment) =
            tx.transactionalWithOutcome {
                when (
                    val preparation =
                        prepareLink(
                            vendorUserId = vendorUserId,
                            vehicleId = vehicleId,
                            sessionFamilyId = sessionFamilyId,
                            expectedCurrentAssignmentId = expectedCurrentAssignmentId,
                        )
                ) {
                    is LinkPreparation.Finished -> {
                        TransactionOutcome.Commit(preparation.result to null)
                    }

                    is LinkPreparation.Ready -> {
                        createLinkedAssignment(
                            context = preparation.context,
                            vendorUserId = vendorUserId,
                            sessionFamilyId = sessionFamilyId,
                            options = options,
                        )
                    }
                }
            }
        return VehicleLinkResult(result, endedPreviousAssignment)
    }

    private suspend fun prepareLink(
        vendorUserId: Long,
        vehicleId: Long,
        sessionFamilyId: String,
        expectedCurrentAssignmentId: Long?,
    ): LinkPreparation {
        val previousState =
            when (val result = currentPreviousAssignment(vendorUserId, sessionFamilyId)) {
                is AppResult.Error -> return LinkPreparation.Finished(AppResult.Error(result.errorType))
                is AppResult.Success -> result.data
            }
        val vehicle =
            when (val result = findLinkableVehicle(vendorUserId, vehicleId, previousState.previousCompanyId)) {
                is AppResult.Error -> return LinkPreparation.Finished(AppResult.Error(result.errorType))
                is AppResult.Success -> result.data
            }

        return existingTargetResult(
            vehicle = vehicle,
            vendorUserId = vendorUserId,
            sessionFamilyId = sessionFamilyId,
            expectedCurrentAssignmentId = expectedCurrentAssignmentId,
        )
            ?: buildReadyLinkPreparation(
                vehicle = vehicle,
                vendorUserId = vendorUserId,
                previousState = previousState,
                expectedCurrentAssignmentId = expectedCurrentAssignmentId,
            )
    }

    private suspend fun buildReadyLinkPreparation(
        vehicle: Vehicle,
        vendorUserId: Long,
        previousState: PreviousAssignmentState,
        expectedCurrentAssignmentId: Long?,
    ): LinkPreparation {
        if (!trackingNoticeChecker.hasAcknowledgedCurrentTrackingNotice(vendorUserId, vehicle.companyId)) {
            return LinkPreparation.Finished(AppResult.Error(VehicleAssignmentError.TRACKING_NOTICE_REQUIRED))
        }

        val previousAssignment = assignmentRepository.findActiveForVendor(vendorUserId)
        val isStale =
            previousAssignment?.id != previousState.assignment?.id ||
                previousAssignment?.id != expectedCurrentAssignmentId
        if (isStale) {
            return LinkPreparation.Finished(AppResult.Error(VehicleAssignmentError.STALE_ASSIGNMENT))
        }

        val targetAdmins =
            membershipRepository.findUserIdsForCompany(vehicle.companyId, CompanyRole.ADMIN).toSet()
        val previousAdmins =
            resolvePreviousCompanyAdmins(
                hasPreviousAssignment = previousAssignment != null,
                previousCompanyId = previousState.previousCompanyId,
                targetCompanyId = vehicle.companyId,
                targetAdmins = targetAdmins,
            )
        return LinkPreparation.Ready(
            LinkStartContext(
                vehicle = vehicle,
                previousAssignment = previousAssignment,
                previousAssignmentRecipients = previousAdmins + vendorUserId,
                targetAssignmentRecipients = targetAdmins + vendorUserId,
            ),
        )
    }

    private suspend fun resolvePreviousCompanyAdmins(
        hasPreviousAssignment: Boolean,
        previousCompanyId: Long?,
        targetCompanyId: Long,
        targetAdmins: Set<Long>,
    ): Set<Long> {
        if (!hasPreviousAssignment) return emptySet()
        if (previousCompanyId == targetCompanyId) return targetAdmins
        val resolvedPreviousCompanyId = checkNotNull(previousCompanyId)
        setTenantCompanyIdInCurrentTransaction(resolvedPreviousCompanyId)
        val admins =
            membershipRepository.findUserIdsForCompany(resolvedPreviousCompanyId, CompanyRole.ADMIN).toSet()
        setTenantCompanyIdInCurrentTransaction(targetCompanyId)
        return admins
    }

    private data class PreviousAssignmentState(
        val assignment: VehicleAssignment?,
        val previousCompanyId: Long?,
    )

    private suspend fun currentPreviousAssignment(
        vendorUserId: Long,
        sessionFamilyId: String,
    ): AppResult<PreviousAssignmentState, VehicleAssignmentError> {
        val assignment = assignmentRepository.findActiveForVendor(vendorUserId)
        if (assignment != null && assignment.sessionFamilyId != sessionFamilyId) {
            return AppResult.Error(VehicleAssignmentError.SHIFT_OWNED_BY_ANOTHER_SESSION)
        }

        val previousCompanyId =
            assignment?.let {
                setSystemRlsScopeInCurrentTransaction()
                vehicleRepository.findById(it.vehicleId)?.companyId
            }
        if (assignment != null && previousCompanyId == null) {
            return AppResult.Error(VehicleAssignmentError.STALE_ASSIGNMENT)
        }
        return AppResult.Success(PreviousAssignmentState(assignment, previousCompanyId))
    }

    private suspend fun existingTargetResult(
        vehicle: Vehicle,
        vendorUserId: Long,
        sessionFamilyId: String,
        expectedCurrentAssignmentId: Long?,
    ): LinkPreparation.Finished? {
        val active = assignmentRepository.findActiveForVehicle(vehicle.id) ?: return null
        val result =
            when {
                active.vendorUserId != vendorUserId -> {
                    AppResult.Error(VehicleAssignmentError.VEHICLE_ALREADY_ASSIGNED)
                }

                active.sessionFamilyId != sessionFamilyId -> {
                    AppResult.Error(VehicleAssignmentError.SHIFT_OWNED_BY_ANOTHER_SESSION)
                }

                !trackingNoticeChecker.hasAcknowledgedCurrentTrackingNotice(vendorUserId, vehicle.companyId) -> {
                    AppResult.Error(VehicleAssignmentError.TRACKING_NOTICE_REQUIRED)
                }

                expectedCurrentAssignmentId != null && active.id != expectedCurrentAssignmentId -> {
                    AppResult.Error(VehicleAssignmentError.STALE_ASSIGNMENT)
                }

                else -> {
                    AppResult.Success(active)
                }
            }
        return LinkPreparation.Finished(result)
    }

    private suspend fun createLinkedAssignment(
        context: LinkStartContext,
        vendorUserId: Long,
        sessionFamilyId: String,
        options: LinkShiftOptions,
    ): LinkTransactionOutcome {
        val now = assignmentRepository.currentDatabaseTime()
        val endedPreviousAssignment =
            context.previousAssignment?.let { previous ->
                val pauseIntervals = assignmentRepository.findPauseIntervals(previous.id)
                val shiftDurationSeconds = computeShiftDurationSeconds(previous.startedAt, now, pauseIntervals)
                if (!assignmentRepository.endAssignment(previous.id, now, shiftDurationSeconds)) {
                    return TransactionOutcome.Commit(
                        AppResult.Error(VehicleAssignmentError.STALE_ASSIGNMENT) to null,
                    )
                }
                previous.copy(endedAt = now, shiftDurationSeconds = shiftDurationSeconds)
            }

        val created =
            assignmentRepository.startAssignment(
                vehicleId = context.vehicle.id,
                vendorUserId = vendorUserId,
                startedAt = now,
                locationSharingConsentedAt = now.takeIf { options.shareLocationWithCustomers },
                sessionFamilyId = sessionFamilyId,
                actorCapacity = options.actorCapacity,
                isDriverContactSharingEnabled = options.isDriverContactSharingEnabled,
            ) ?: return handleConcurrentStartConflict(
                context = context,
                vendorUserId = vendorUserId,
                sessionFamilyId = sessionFamilyId,
                endedPreviousAssignment = endedPreviousAssignment,
            )

        val syncChanges =
            buildList {
                endedPreviousAssignment?.let { assignment ->
                    addAll(
                        SyncChange.forUsers(
                            userIds = context.previousAssignmentRecipients,
                            entityType = SyncEntityType.VEHICLE_ASSIGNMENT,
                            entityId = assignment.id,
                            operation = SyncOperation.UPSERT,
                        ),
                    )
                }
                addAll(
                    SyncChange.forUsers(
                        userIds = context.targetAssignmentRecipients,
                        entityType = SyncEntityType.VEHICLE_ASSIGNMENT,
                        entityId = created.id,
                        operation = SyncOperation.UPSERT,
                    ),
                )
            }
        syncService.recordChanges(syncChanges)
        return TransactionOutcome.Commit(AppResult.Success(created) to endedPreviousAssignment)
    }

    private suspend fun handleConcurrentStartConflict(
        context: LinkStartContext,
        vendorUserId: Long,
        sessionFamilyId: String,
        endedPreviousAssignment: VehicleAssignment?,
    ): LinkTransactionOutcome {
        val winner = assignmentRepository.findActiveForVehicle(context.vehicle.id)
        if (winner != null && winner.vendorUserId == vendorUserId) {
            if (winner.sessionFamilyId != sessionFamilyId) {
                return TransactionOutcome.Rollback(
                    AppResult.Error(VehicleAssignmentError.SHIFT_OWNED_BY_ANOTHER_SESSION) to null,
                )
            }
            endedPreviousAssignment?.let { previous ->
                syncService.recordChanges(
                    SyncChange.forUsers(
                        userIds = context.previousAssignmentRecipients,
                        entityType = SyncEntityType.VEHICLE_ASSIGNMENT,
                        entityId = previous.id,
                        operation = SyncOperation.UPSERT,
                    ),
                )
            }
            return TransactionOutcome.Commit(AppResult.Success(winner) to endedPreviousAssignment)
        }

        val hasStaleState =
            context.previousAssignment == null &&
                assignmentRepository.findActiveForVendor(vendorUserId) != null
        val error =
            if (hasStaleState) {
                VehicleAssignmentError.STALE_ASSIGNMENT
            } else {
                VehicleAssignmentError.VEHICLE_ALREADY_ASSIGNED
            }
        return TransactionOutcome.Rollback(AppResult.Error(error) to null)
    }

    private suspend fun findLinkableVehicle(
        vendorUserId: Long,
        vehicleId: Long,
        previousCompanyId: Long?,
    ): AppResult<Vehicle, VehicleAssignmentError> {
        setSystemRlsScopeInCurrentTransaction()
        val initialVehicle =
            vehicleRepository.findById(vehicleId)
                ?: return AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND)
        setTenantCompanyIdInCurrentTransaction(initialVehicle.companyId)
        lockCompaniesForLink(vendorUserId, initialVehicle.companyId, previousCompanyId)
            ?.let { return AppResult.Error(it) }

        val vehicle = vehicleRepository.findByIdForUpdate(vehicleId)
        val isMissingOrHidden =
            vehicle == null || vehicle.companyId != initialVehicle.companyId || vehicle.isQuarantined
        return when {
            isMissingOrHidden -> {
                AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND)
            }

            vehicle.archivedAt != null -> {
                AppResult.Error(VehicleAssignmentError.VEHICLE_ARCHIVED)
            }

            membershipRepository.find(vehicle.companyId, vendorUserId) == null -> {
                AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND)
            }

            else -> {
                AppResult.Success(vehicle)
            }
        }
    }

    private suspend fun lockCompaniesForLink(
        vendorUserId: Long,
        targetCompanyId: Long,
        previousCompanyId: Long?,
    ): VehicleAssignmentError? {
        if (membershipRepository.find(targetCompanyId, vendorUserId) == null) {
            return VehicleAssignmentError.VEHICLE_NOT_FOUND
        }
        val companyIdsToLock = listOfNotNull(targetCompanyId, previousCompanyId).distinct().sorted()
        val missingCompanyId = companyIdsToLock.firstOrNull { companyRepository.findByIdForUpdate(it) == null }
        return when (missingCompanyId) {
            null -> null
            targetCompanyId -> VehicleAssignmentError.VEHICLE_NOT_FOUND
            else -> VehicleAssignmentError.STALE_ASSIGNMENT
        }
    }
}
