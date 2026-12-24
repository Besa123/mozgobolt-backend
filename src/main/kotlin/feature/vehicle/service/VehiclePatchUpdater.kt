/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.media.MediaDeletionOutboxRepository
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.patch.applyNonNullTo
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.model.PictureUrl
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicle.domain.model.VehicleConstraints
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehicleUpdate

private data class PictureUpdate(
    val url: String?,
    val storageKey: String?,
    val storageKeyToDelete: String?,
)

@Suppress("LongParameterList")
internal class VehiclePatchUpdater(
    private val vehicleRepository: VehicleRepository,
    private val membershipRepository: CompanyMembershipRepository,
    private val syncService: SyncService,
    private val mediaDeletionOutboxRepository: MediaDeletionOutboxRepository,
    private val tx: TransactionalRunner,
    private val requireAdminAccess: suspend (adminUserId: Long, companyId: Long) -> VehicleError?,
    private val allowedPictureHosts: Set<String> = emptySet(),
) {
    suspend fun update(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        update: VehicleUpdate,
        expectedVersion: Long,
    ): AppResult<Vehicle, VehicleError> {
        val validatedPlate =
            validatePatchLicensePlate(update.licensePlate)
                ?: return AppResult.Error(VehicleError.INVALID_LICENSE_PLATE)
        val validatedPictureUrl =
            validatePatchPictureUrl(update.pictureUrl, vehicleId, allowedPictureHosts)
                ?: return AppResult.Error(VehicleError.INVALID_IMAGE)

        val (result, _) =
            tx.transactional {
                setTenantCompanyIdInCurrentTransaction(companyId)
                findEditableVehicle(adminUserId, companyId, vehicleId).fold(
                    onError = { AppResult.Error<VehicleError>(it) to null },
                    onSuccess = { existing ->
                        applyValidatedUpdate(
                            existing = existing,
                            companyId = companyId,
                            validatedPlate = validatedPlate,
                            pictureUrl = validatedPictureUrl,
                            expectedVersion = expectedVersion,
                        )
                    },
                )
            }

        return result
    }

    private suspend fun findEditableVehicle(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
    ): AppResult<Vehicle, VehicleError> {
        requireAdminAccess(adminUserId, companyId)?.let { return AppResult.Error(it) }
        val existing =
            vehicleRepository.findByIdForUpdate(vehicleId)
                ?: return AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)

        return if (existing.companyId == companyId && existing.archivedAt == null) {
            AppResult.Success(existing)
        } else {
            AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
        }
    }

    @Suppress("ReturnCount")
    private suspend fun applyValidatedUpdate(
        existing: Vehicle,
        companyId: Long,
        validatedPlate: PatchField<String>,
        pictureUrl: PatchField<String>,
        expectedVersion: Long,
    ): Pair<AppResult<Vehicle, VehicleError>, String?> {
        val nextLicensePlate = validatedPlate.applyNonNullTo(existing.licensePlate)
        val pictureUpdate =
            existing.resolvePictureUpdate(pictureUrl)
                ?: return AppResult.Error<VehicleError>(VehicleError.INVALID_IMAGE) to null
        val isPlateTaken =
            nextLicensePlate != existing.licensePlate &&
                vehicleRepository.findByCompanyAndPlate(companyId, nextLicensePlate)?.run { id != existing.id } == true
        val failure =
            when {
                existing.version != expectedVersion -> VehicleError.PRECONDITION_FAILED
                isPlateTaken -> VehicleError.LICENSE_PLATE_TAKEN
                else -> null
            }
        if (failure != null) return AppResult.Error<VehicleError>(failure) to null

        val isPlateUnchanged = existing.licensePlate == nextLicensePlate
        val isPictureUnchanged =
            existing.pictureUrl == pictureUpdate.url &&
                existing.pictureStorageKey == pictureUpdate.storageKey
        if (isPlateUnchanged && isPictureUnchanged) {
            return AppResult.Success(existing) to null
        }

        return persistUpdate(
            existing = existing,
            companyId = companyId,
            licensePlate = nextLicensePlate,
            pictureUpdate = pictureUpdate,
            expectedVersion = expectedVersion,
        )
    }

    private suspend fun persistUpdate(
        existing: Vehicle,
        companyId: Long,
        licensePlate: String,
        pictureUpdate: PictureUpdate,
        expectedVersion: Long,
    ): Pair<AppResult<Vehicle, VehicleError>, String?> {
        val updated =
            vehicleRepository.updateDetails(
                vehicleId = existing.id,
                companyId = companyId,
                licensePlate = licensePlate,
                pictureUrl = pictureUpdate.url,
                pictureStorageKey = pictureUpdate.storageKey,
                expectedVersion = expectedVersion,
            ) ?: return AppResult.Error<VehicleError>(VehicleError.PRECONDITION_FAILED) to null
        if (pictureUpdate.storageKeyToDelete != null) {
            mediaDeletionOutboxRepository.enqueue(listOf(pictureUpdate.storageKeyToDelete))
        }
        syncService.recordChanges(
            SyncChange.forUsers(
                userIds = membershipRepository.findUserIdsForCompany(companyId),
                entityType = SyncEntityType.VEHICLE,
                entityId = existing.id,
                operation = SyncOperation.UPSERT,
            ),
        )
        return AppResult.Success(updated) to pictureUpdate.storageKeyToDelete
    }
}

private fun Vehicle.resolvePictureUpdate(pictureUrl: PatchField<String>): PictureUpdate? =
    when (pictureUrl) {
        PatchField.Omitted -> {
            PictureUpdate(
                url = this.pictureUrl,
                storageKey = this.pictureStorageKey,
                storageKeyToDelete = null,
            )
        }

        PatchField.Null -> {
            PictureUpdate(
                url = null,
                storageKey = null,
                storageKeyToDelete = this.pictureStorageKey,
            )
        }

        is PatchField.Value -> {
            val nextUrl = pictureUrl.value
            val selfRoute = PictureUrl.selfRoute(this.id)
            when {
                nextUrl == selfRoute && this.pictureUrl != selfRoute -> {
                    null
                }

                nextUrl == this.pictureUrl -> {
                    PictureUpdate(
                        url = this.pictureUrl,
                        storageKey = this.pictureStorageKey,
                        storageKeyToDelete = null,
                    )
                }

                else -> {
                    PictureUpdate(
                        url = nextUrl,
                        storageKey = null,
                        storageKeyToDelete = this.pictureStorageKey,
                    )
                }
            }
        }
    }

private fun validatePatchPictureUrl(
    pictureUrl: PatchField<String>,
    vehicleId: Long,
    allowedPictureHosts: Set<String>,
): PatchField<String>? =
    when (pictureUrl) {
        PatchField.Omitted -> {
            PatchField.Omitted
        }

        PatchField.Null -> {
            PatchField.Null
        }

        is PatchField.Value -> {
            val parsed = PictureUrl.parseForVehicle(pictureUrl.value, vehicleId, allowedPictureHosts)
            parsed?.let { PatchField.Value(it.value) }
        }
    }

private fun validatePatchLicensePlate(licensePlate: PatchField<String>): PatchField<String>? =
    when (licensePlate) {
        PatchField.Omitted -> {
            PatchField.Omitted
        }

        PatchField.Null -> {
            null
        }

        is PatchField.Value -> {
            val trimmed = licensePlate.value.trim()
            if (trimmed.isEmpty() || trimmed.length > VehicleConstraints.LICENSE_PLATE_MAX_LENGTH) {
                null
            } else {
                PatchField.Value(trimmed)
            }
        }
    }
