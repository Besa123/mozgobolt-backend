/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.media.ImageSanitizer
import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.media.ImageStorageUnavailableException
import com.mozgobolt.core.domain.media.MediaDeletionOutboxRepository
import com.mozgobolt.core.domain.media.SanitizedImage
import com.mozgobolt.core.domain.security.VirusScanResult
import com.mozgobolt.core.domain.security.VirusScanner
import com.mozgobolt.core.utility.functions.runNonCancellableCleanup
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.core.utility.functions.runSuspendWithFailureCleanup
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.MembershipCheck
import com.mozgobolt.feature.company.domain.requireAdminMembership
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.model.PictureUrl
import com.mozgobolt.feature.vehicle.domain.model.UpdateVehiclePictureWithConsent
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehiclePicture
import com.mozgobolt.feature.vehicle.domain.model.VehiclePictureResult
import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.Path
import java.time.Clock
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}
private val ORPHAN_CLEANUP_TIMEOUT = 5.seconds

private fun pictureStorageKey(
    vehicleId: Long,
    version: UUID,
) = "vehicles/$vehicleId/$version"

internal data class VehicleMediaPorts(
    val imageSanitizer: ImageSanitizer,
    val virusScanner: VirusScanner,
    val imageStorage: ImageStorage,
    val mediaDeletionOutboxRepository: MediaDeletionOutboxRepository,
)

internal class VehiclePictureHandler(
    private val vehicleRepository: VehicleRepository,
    private val membershipRepository: CompanyMembershipRepository,
    private val syncService: SyncService,
    private val media: VehicleMediaPorts,
    private val tx: TransactionalRunner,
    private val requireAdminAccess: suspend (adminUserId: Long, companyId: Long) -> VehicleError?,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun canUploadPicture(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        expectedVersion: Long? = null,
    ): VehicleError? =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            when (membershipRepository.requireAdminMembership(companyId, adminUserId)) {
                MembershipCheck.NotAMember -> {
                    VehicleError.NOT_A_MEMBER
                }

                MembershipCheck.NotAdmin -> {
                    VehicleError.NOT_ADMIN
                }

                is MembershipCheck.Admin -> {
                    val existing = vehicleRepository.findById(vehicleId)
                    when {
                        existing == null || existing.companyId != companyId || !existing.isVisible -> {
                            VehicleError.VEHICLE_NOT_FOUND
                        }

                        expectedVersion != null && existing.version != expectedVersion -> {
                            VehicleError.PRECONDITION_FAILED
                        }

                        else -> {
                            null
                        }
                    }
                }
            }
        }

    suspend fun uploadVehiclePicture(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        file: Path,
        expectedVersion: Long? = null,
    ): AppResult<Vehicle, VehicleError> {
        val sanitized =
            when (
                val prepared =
                    prepareUploadImage(
                        adminUserId = adminUserId,
                        companyId = companyId,
                        vehicleId = vehicleId,
                        file = file,
                        expectedVersion = expectedVersion,
                    )
            ) {
                is AppResult.Error -> return prepared
                is AppResult.Success -> prepared.data
            }

        val newStorageKey = pictureStorageKey(vehicleId, UUID.randomUUID())
        runSuspendCatching {
            media.imageStorage.store(newStorageKey, sanitized.bytes)
        }.onError { failure ->
            return AppResult.Error(failure.toVehicleStorageErrorOrThrow())
        }

        val result =
            persistUploadedPictureOrCleanup(
                adminUserId = adminUserId,
                companyId = companyId,
                vehicleId = vehicleId,
                newStorageKey = newStorageKey,
                expectedVersion = expectedVersion,
            )

        if (result is AppResult.Error) {
            runNonCancellableCleanup(
                timeout = ORPHAN_CLEANUP_TIMEOUT,
                onTimeout = { logger.warn { "Timed out cleaning up orphaned picture key=$newStorageKey" } },
            ) {
                deleteOrEnqueueOrphan(companyId = companyId, storageKey = newStorageKey)
            }
        }
        return result
    }

    private suspend fun persistUploadedPictureOrCleanup(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        newStorageKey: String,
        expectedVersion: Long?,
    ): AppResult<Vehicle, VehicleError> =
        // Keep the new key if the transaction throws: a lost commit response makes it impossible
        // to know whether the database now points at this object.
        runSuspendWithFailureCleanup(
            cleanupTimeout = ORPHAN_CLEANUP_TIMEOUT,
            onCleanupTimeout = { logger.warn { "Timed out cleaning up orphaned picture key=$newStorageKey" } },
            onFailureOrCancellation = {
                deletePictureKeyIfUnreferenced(
                    companyId = companyId,
                    vehicleId = vehicleId,
                    storageKey = newStorageKey,
                )
            },
        ) {
            persistUploadedPicture(
                adminUserId = adminUserId,
                companyId = companyId,
                vehicleId = vehicleId,
                newStorageKey = newStorageKey,
                expectedVersion = expectedVersion,
            )
        }

    private suspend fun prepareUploadImage(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        file: Path,
        expectedVersion: Long?,
    ): AppResult<SanitizedImage, VehicleError> {
        canUploadPicture(
            adminUserId = adminUserId,
            companyId = companyId,
            vehicleId = vehicleId,
            expectedVersion = expectedVersion,
        )?.let { return AppResult.Error(it) }
        media.virusScanner
            .scan(file)
            .toVehicleErrorOrNull()
            ?.let { return AppResult.Error(it) }
        return media.imageSanitizer.sanitize(file).mapError { VehicleError.INVALID_IMAGE }
    }

    suspend fun getVehiclePictureForViewer(
        viewerUserId: Long,
        vehicleId: Long,
        findVehicleForViewer: suspend (Long, Long) -> AppResult<Vehicle, VehicleError>,
    ): AppResult<VehiclePicture, VehicleError> =
        getVehiclePictureForViewer(
            viewerUserId = viewerUserId,
            vehicleId = vehicleId,
            findVehicleForViewer = findVehicleForViewer,
            isNotModified = { false },
        ).flatMap { pictureResult ->
            when (pictureResult) {
                is VehiclePictureResult.Content -> AppResult.Success(pictureResult.picture)
                is VehiclePictureResult.NotModified -> AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
            }
        }

    suspend fun getVehiclePictureForViewer(
        viewerUserId: Long,
        vehicleId: Long,
        findVehicleForViewer: suspend (Long, Long) -> AppResult<Vehicle, VehicleError>,
        isNotModified: (Long) -> Boolean,
    ): AppResult<VehiclePictureResult, VehicleError> =
        findVehicleForViewer(viewerUserId, vehicleId).flatMapSuspend { vehicle ->
            readVehiclePicture(vehicle, vehicleId, isNotModified)
        }

    internal suspend fun readVehiclePicture(
        vehicle: Vehicle,
        vehicleId: Long,
        isNotModified: (Long) -> Boolean,
    ): AppResult<VehiclePictureResult, VehicleError> {
        val storageKey =
            vehicle.pictureStorageKey?.takeIf {
                !vehicle.isQuarantined && vehicle.pictureUrl == PictureUrl.selfRoute(vehicleId)
            }
        return when {
            storageKey == null -> {
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
            }

            isNotModified(vehicle.version) -> {
                AppResult.Success(VehiclePictureResult.NotModified(vehicle.version))
            }

            else -> {
                runSuspendCatching { media.imageStorage.read(storageKey) }.fold(
                    onSuccess = { bytes ->
                        bytes?.let {
                            AppResult.Success(
                                VehiclePictureResult.Content(VehiclePicture(bytes = it, version = vehicle.version)),
                            )
                        } ?: AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
                    },
                    onError = { failure -> AppResult.Error(failure.toVehicleStorageErrorOrThrow()) },
                )
            }
        }
    }

    private suspend fun persistUploadedPicture(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        newStorageKey: String,
        expectedVersion: Long?,
    ): AppResult<Vehicle, VehicleError> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            when (val validation = validateUploadTarget(adminUserId, companyId, vehicleId, expectedVersion)) {
                is AppResult.Error -> {
                    validation
                }

                is AppResult.Success -> {
                    commitUploadedPicture(
                        existing = validation.data,
                        adminUserId = adminUserId,
                        companyId = companyId,
                        newStorageKey = newStorageKey,
                        expectedVersion = expectedVersion,
                    )
                }
            }
        }

    private suspend fun validateUploadTarget(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        expectedVersion: Long?,
    ): AppResult<Vehicle, VehicleError> {
        requireAdminAccess(adminUserId, companyId)?.let { return AppResult.Error(it) }
        val existing = vehicleRepository.findByIdForUpdate(vehicleId)
        return when {
            existing == null || existing.companyId != companyId || !existing.isVisible -> {
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
            }

            expectedVersion != null && existing.version != expectedVersion -> {
                AppResult.Error(VehicleError.PRECONDITION_FAILED)
            }

            else -> {
                AppResult.Success(existing)
            }
        }
    }

    private suspend fun commitUploadedPicture(
        existing: Vehicle,
        adminUserId: Long,
        companyId: Long,
        newStorageKey: String,
        expectedVersion: Long?,
    ): AppResult<Vehicle, VehicleError> {
        val previousStorageKey = existing.pictureStorageKey
        val fallbackError =
            if (expectedVersion != null) VehicleError.PRECONDITION_FAILED else VehicleError.VEHICLE_NOT_FOUND
        val updated =
            vehicleRepository.updatePictureWithConsent(
                UpdateVehiclePictureWithConsent(
                    vehicleId = existing.id,
                    pictureUrl = PictureUrl.selfRoute(existing.id),
                    pictureStorageKey = newStorageKey,
                    expectedVersion = expectedVersion,
                    photoConsentAttestedAt = clock.instant(),
                    photoConsentAttestedByUserId = adminUserId,
                ),
            ) ?: return AppResult.Error(fallbackError)
        if (previousStorageKey != null && previousStorageKey != newStorageKey) {
            media.mediaDeletionOutboxRepository.enqueue(listOf(previousStorageKey))
        }
        syncService.recordChanges(
            SyncChange.forUsers(
                userIds = membershipRepository.findUserIdsForCompany(companyId),
                entityType = SyncEntityType.VEHICLE,
                entityId = existing.id,
                operation = SyncOperation.UPSERT,
            ),
        )
        return AppResult.Success(updated)
    }

    private suspend fun deletePictureKeyIfUnreferenced(
        companyId: Long,
        vehicleId: Long,
        storageKey: String,
    ) {
        val currentStorageKeyResult =
            runSuspendCatching {
                tx.transactional {
                    setTenantCompanyIdInCurrentTransaction(companyId)
                    vehicleRepository.findById(vehicleId)?.pictureStorageKey
                }
            }
        val currentStorageKey =
            currentStorageKeyResult.fold(
                onSuccess = { it },
                onError = { failure ->
                    logger.warn(failure) {
                        "Could not verify whether an uploaded image is referenced for " +
                            "vehicleId=$vehicleId; preserving it"
                    }
                    return
                },
            )
        if (currentStorageKey != storageKey) {
            deleteOrEnqueueOrphan(companyId = companyId, storageKey = storageKey)
        }
    }

    private suspend fun deleteOrEnqueueOrphan(
        companyId: Long,
        storageKey: String,
    ) {
        val failedKeys =
            runSuspendCatching {
                media.imageStorage.deleteKeys(listOf(storageKey))
            }.fold(
                onSuccess = { it },
                onError = { setOf(storageKey) },
            )
        if (failedKeys.isNotEmpty()) {
            runSuspendCatching {
                tx.transactional {
                    setTenantCompanyIdInCurrentTransaction(companyId)
                    media.mediaDeletionOutboxRepository.enqueue(failedKeys.toList())
                }
            }.onError { failure ->
                logger.warn(failure) { "Failed to enqueue orphaned image key for deferred deletion" }
            }
        }
    }
}

private fun VirusScanResult.toVehicleErrorOrNull(): VehicleError? =
    when (this) {
        VirusScanResult.Clean -> null
        is VirusScanResult.Infected -> VehicleError.INVALID_IMAGE
        VirusScanResult.Unavailable -> VehicleError.VIRUS_SCANNER_UNAVAILABLE
    }

private fun Throwable.toVehicleStorageErrorOrThrow(): VehicleError =
    if (this is ImageStorageUnavailableException) {
        VehicleError.MEDIA_STORAGE_UNAVAILABLE
    } else {
        throw this
    }
