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
import com.mozgobolt.core.domain.security.VirusScanResult
import com.mozgobolt.core.domain.security.VirusScanner
import com.mozgobolt.core.utility.functions.runSuspendCatching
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.time.Clock
import java.util.UUID

private val logger = KotlinLogging.logger {}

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

@Suppress("LongParameterList")
internal class VehiclePictureHandler(
    private val vehicleRepository: VehicleRepository,
    private val membershipRepository: CompanyMembershipRepository,
    private val syncService: SyncService,
    private val media: VehicleMediaPorts,
    private val tx: TransactionalRunner,
    private val requireAdminAccess: suspend (adminUserId: Long, companyId: Long) -> VehicleError?,
    private val clock: Clock = Clock.systemUTC(),
) {
    @Suppress("ReturnCount")
    suspend fun canUploadPicture(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        expectedVersion: Long? = null,
    ): VehicleError? =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            when (membershipRepository.requireAdminMembership(companyId, adminUserId)) {
                MembershipCheck.NotAMember -> return@transactional VehicleError.NOT_A_MEMBER
                MembershipCheck.NotAdmin -> return@transactional VehicleError.NOT_ADMIN
                is MembershipCheck.Admin -> Unit
            }
            val existing = vehicleRepository.findById(vehicleId) ?: return@transactional VehicleError.VEHICLE_NOT_FOUND
            if (existing.companyId != companyId || !existing.isVisible) {
                return@transactional VehicleError.VEHICLE_NOT_FOUND
            }
            if (expectedVersion != null && existing.version != expectedVersion) {
                VehicleError.PRECONDITION_FAILED
            } else {
                null
            }
        }

    @Suppress("ReturnCount")
    suspend fun uploadVehiclePicture(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        file: Path,
        expectedVersion: Long? = null,
    ): AppResult<Vehicle, VehicleError> {
        val precheckError =
            canUploadPicture(
                adminUserId = adminUserId,
                companyId = companyId,
                vehicleId = vehicleId,
                expectedVersion = expectedVersion,
            )
        precheckError?.let { return AppResult.Error(it) }

        val scanResult = media.virusScanner.scan(file)
        scanResult.toVehicleErrorOrNull()?.let { return AppResult.Error(it) }

        val sanitized =
            when (val result = media.imageSanitizer.sanitize(file)) {
                is AppResult.Error -> return AppResult.Error(VehicleError.INVALID_IMAGE)
                is AppResult.Success -> result.data
            }

        val newStorageKey = pictureStorageKey(vehicleId, UUID.randomUUID())
        runSuspendCatching {
            media.imageStorage.store(newStorageKey, sanitized.bytes)
        }.onError { failure ->
            return AppResult.Error(failure.toVehicleStorageErrorOrThrow())
        }

        // Keep the new key if the transaction throws: a lost commit response makes it impossible
        // to know whether the database now points at this object.
        val result =
            runSuspendCatching {
                persistUploadedPicture(
                    adminUserId = adminUserId,
                    companyId = companyId,
                    vehicleId = vehicleId,
                    newStorageKey = newStorageKey,
                    expectedVersion = expectedVersion,
                )
            }.foldSuspend(
                onSuccess = { it },
                onError = { failure ->
                    withContext(NonCancellable) {
                        deletePictureKeyIfUnreferenced(
                            companyId = companyId,
                            vehicleId = vehicleId,
                            storageKey = newStorageKey,
                        )
                    }
                    throw failure
                },
            )

        if (result is AppResult.Error) {
            withContext(NonCancellable) {
                deleteOrEnqueueOrphan(companyId = companyId, storageKey = newStorageKey)
            }
        }
        return result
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

    @Suppress("ReturnCount")
    internal suspend fun readVehiclePicture(
        vehicle: Vehicle,
        vehicleId: Long,
        isNotModified: (Long) -> Boolean,
    ): AppResult<VehiclePictureResult, VehicleError> {
        if (vehicle.isQuarantined) {
            return AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
        }
        val storageKey =
            vehicle.pictureStorageKey?.takeIf { vehicle.pictureUrl == PictureUrl.selfRoute(vehicleId) }
                ?: return AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
        if (isNotModified(vehicle.version)) {
            return AppResult.Success(VehiclePictureResult.NotModified(vehicle.version))
        }
        val readResult = runSuspendCatching { media.imageStorage.read(storageKey) }
        return readResult.fold(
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

    @Suppress("ReturnCount")
    private suspend fun validateUploadTarget(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        expectedVersion: Long?,
    ): AppResult<Vehicle, VehicleError> {
        requireAdminAccess(adminUserId, companyId)?.let { return AppResult.Error(it) }
        val existing =
            vehicleRepository.findByIdForUpdate(vehicleId)
                ?: return AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
        if (existing.companyId != companyId || !existing.isVisible) {
            return AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
        }
        if (expectedVersion != null && existing.version != expectedVersion) {
            return AppResult.Error(VehicleError.PRECONDITION_FAILED)
        }
        return AppResult.Success(existing)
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
