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
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentConstraints
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError

internal data class VehicleLinkResult(
    val result: AppResult<VehicleAssignment, VehicleAssignmentError>,
    val endedPreviousAssignment: VehicleAssignment?,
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
) {
    suspend fun link(
        vendorUserId: Long,
        vehicleId: Long,
        sessionFamilyId: String,
        shareLocationWithCustomers: Boolean,
        expectedCurrentAssignmentId: Long?,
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
                            shareLocationWithCustomers = shareLocationWithCustomers,
                        )
                    }
                }
            }
        return VehicleLinkResult(result, endedPreviousAssignment)
    }

    @Suppress("ReturnCount")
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
            when (
                val result =
                    findLinkableVehicle(vendorUserId, vehicleId, previousState.previousCompanyId)
            ) {
                is AppResult.Error -> return LinkPreparation.Finished(AppResult.Error(result.errorType))
                is AppResult.Success -> result.data
            }

        existingTargetResult(vehicle, vendorUserId, sessionFamilyId)?.let { return it }

        val previousAssignment = assignmentRepository.findActiveForVendor(vendorUserId)
        if (previousAssignment?.id != previousState.assignment?.id ||
            previousAssignment?.id != expectedCurrentAssignmentId
        ) {
            return LinkPreparation.Finished(AppResult.Error(VehicleAssignmentError.STALE_ASSIGNMENT))
        }

        val targetMembers = membershipRepository.findUserIdsForCompany(vehicle.companyId).toSet()
        val previousMembers =
            when {
                previousAssignment == null -> {
                    emptySet()
                }

                previousState.previousCompanyId == vehicle.companyId -> {
                    targetMembers
                }

                else -> {
                    val previousCompanyId = checkNotNull(previousState.previousCompanyId)
                    setTenantCompanyIdInCurrentTransaction(previousCompanyId)
                    val members = membershipRepository.findUserIdsForCompany(previousCompanyId).toSet()
                    setTenantCompanyIdInCurrentTransaction(vehicle.companyId)
                    members
                }
            }
        return LinkPreparation.Ready(
            LinkStartContext(
                vehicle = vehicle,
                previousAssignment = previousAssignment,
                previousAssignmentRecipients = previousMembers + vendorUserId,
                targetAssignmentRecipients = targetMembers + vendorUserId,
            ),
        )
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
        shareLocationWithCustomers: Boolean,
    ): LinkTransactionOutcome {
        val now = assignmentRepository.currentDatabaseTime()
        val endedPreviousAssignment =
            context.previousAssignment?.let { previous ->
                if (!assignmentRepository.endAssignment(previous.id, now)) {
                    return TransactionOutcome.Commit(
                        AppResult.Error(VehicleAssignmentError.STALE_ASSIGNMENT) to null,
                    )
                }
                previous.copy(endedAt = now)
            }

        val created =
            assignmentRepository.startAssignment(
                vehicleId = context.vehicle.id,
                vendorUserId = vendorUserId,
                startedAt = now,
                locationSharingConsentedAt = now.takeIf { shareLocationWithCustomers },
                sessionFamilyId = sessionFamilyId,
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

    @Suppress("ReturnCount")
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
        if (membershipRepository.find(initialVehicle.companyId, vendorUserId) == null) {
            return AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND)
        }
        val companyIdsToLock = listOfNotNull(initialVehicle.companyId, previousCompanyId).distinct().sorted()
        for (companyId in companyIdsToLock) {
            if (companyRepository.findByIdForUpdate(companyId) == null) {
                return AppResult.Error(
                    if (companyId == initialVehicle.companyId) {
                        VehicleAssignmentError.VEHICLE_NOT_FOUND
                    } else {
                        VehicleAssignmentError.STALE_ASSIGNMENT
                    },
                )
            }
        }

        val vehicle =
            vehicleRepository.findByIdForUpdate(vehicleId)
                ?: return AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND)
        if (vehicle.companyId != initialVehicle.companyId) {
            return AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND)
        }
        if (vehicle.archivedAt != null) return AppResult.Error(VehicleAssignmentError.VEHICLE_ARCHIVED)
        if (membershipRepository.find(vehicle.companyId, vendorUserId) == null) {
            return AppResult.Error(VehicleAssignmentError.VEHICLE_NOT_FOUND)
        }

        return AppResult.Success(vehicle)
    }
}
