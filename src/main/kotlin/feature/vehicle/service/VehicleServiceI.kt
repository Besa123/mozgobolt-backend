/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.media.ImageSanitizer
import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.MAX_ALLOWED_PAGE_SIZE
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.security.VirusScanResult
import com.mozgobolt.core.domain.security.VirusScanner
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.company.domain.MembershipCheck
import com.mozgobolt.feature.company.domain.requireAdminMembership
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.VehicleService
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehiclePicture
import com.mozgobolt.feature.vehicle.domain.model.VehicleUpdate
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.file.Path
import java.util.UUID

private val logger = KotlinLogging.logger {}

private fun pictureStorageKey(
    vehicleId: Long,
    version: UUID,
) = "vehicles/$vehicleId/$version"

private fun pictureRoute(vehicleId: Long) = "/api/v1/vehicles/$vehicleId/picture"

@Suppress("LongParameterList")
class VehicleServiceI(
    private val companyRepository: CompanyRepository,
    private val vehicleRepository: VehicleRepository,
    private val membershipRepository: CompanyMembershipRepository,
    private val vehicleAssignmentService: VehicleAssignmentService,
    private val syncService: SyncService,
    private val imageSanitizer: ImageSanitizer,
    private val virusScanner: VirusScanner,
    private val imageStorage: ImageStorage,
    private val tx: TransactionalRunner,
    private val vehicleLocationHub: VehicleLocationHub? = null,
) : VehicleService {
    private val patchUpdater =
        VehiclePatchUpdater(
            vehicleRepository = vehicleRepository,
            membershipRepository = membershipRepository,
            syncService = syncService,
            imageStorage = imageStorage,
            tx = tx,
            requireAdminAccess = ::requireAdminAccess,
        )

    override suspend fun verifyAdminAccess(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<Unit, VehicleError> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            when (membershipRepository.requireAdminMembership(companyId, adminUserId)) {
                MembershipCheck.NotAMember -> AppResult.Error(VehicleError.NOT_A_MEMBER)
                MembershipCheck.NotAdmin -> AppResult.Error(VehicleError.NOT_ADMIN)
                is MembershipCheck.Admin -> AppResult.Success(Unit)
            }
        }

    @Suppress("ReturnCount")
    override suspend fun createVehicle(
        adminUserId: Long,
        companyId: Long,
        label: String,
        licensePlate: String,
        pictureUrl: String?,
    ): AppResult<Vehicle, VehicleError> {
        val trimmedLabel = label.trim()
        val trimmedPlate = licensePlate.trim()

        return tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            requireAdminAccess(adminUserId, companyId)?.let {
                return@transactional AppResult.Error(it)
            }

            val vehicle =
                vehicleRepository.create(
                    companyId = companyId,
                    label = trimmedLabel,
                    licensePlate = trimmedPlate,
                    pictureUrl = pictureUrl,
                ) ?: return@transactional AppResult.Error(VehicleError.LICENSE_PLATE_TAKEN)
            syncService.recordChanges(
                SyncChange.forUsers(
                    userIds = membershipRepository.findUserIdsForCompany(companyId),
                    entityType = SyncEntityType.VEHICLE,
                    entityId = vehicle.id,
                    operation = SyncOperation.UPSERT,
                ),
            )

            AppResult.Success(vehicle)
        }
    }

    override suspend fun updateVehicle(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        update: VehicleUpdate,
        expectedVersion: Long,
    ): AppResult<Vehicle, VehicleError> =
        patchUpdater.update(
            adminUserId = adminUserId,
            companyId = companyId,
            vehicleId = vehicleId,
            update = update,
            expectedVersion = expectedVersion,
        )

    override suspend fun listCompanyVehicles(
        userId: Long,
        companyId: Long,
        maxPageSize: Int,
        cursor: IdKeysetCursor?,
    ): AppResult<PageResult<Vehicle>, VehicleError> {
        val boundedLimit = maxPageSize.coerceIn(1, MAX_ALLOWED_PAGE_SIZE)
        return tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            membershipRepository.find(companyId, userId)
                ?: return@transactional AppResult.Error(VehicleError.NOT_A_MEMBER)

            AppResult.Success(vehicleRepository.findPageByCompany(companyId, boundedLimit, cursor))
        }
    }

    override suspend fun findVehicle(vehicleId: Long): AppResult<Vehicle, VehicleError> =
        tx.transactional {
            setSystemRlsScopeInCurrentTransaction()
            val vehicle = vehicleRepository.findById(vehicleId)
            if (vehicle == null || vehicle.archivedAt != null) {
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
            } else {
                AppResult.Success(vehicle)
            }
        }

    override suspend fun findVehicleForViewer(
        viewerUserId: Long,
        vehicleId: Long,
    ): AppResult<Vehicle, VehicleError> =
        tx.transactional {
            setSystemRlsScopeInCurrentTransaction()
            val vehicle = vehicleRepository.findById(vehicleId)
            if (vehicle == null || vehicle.archivedAt != null) {
                return@transactional AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
            }
            val isCompanyMember = membershipRepository.find(vehicle.companyId, viewerUserId) != null
            val isPubliclyLive =
                if (vehicleLocationHub != null) {
                    vehicleLocationHub.lastKnownLocation(vehicleId)?.sharesLocationWithCustomers == true
                } else {
                    vehicleAssignmentService.findActiveForVehicle(vehicleId)?.sharesLocationWithCustomers == true
                }
            if (isCompanyMember || isPubliclyLive) {
                AppResult.Success(vehicle)
            } else {
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
            }
        }

    @Suppress("ReturnCount")
    override suspend fun archiveVehicle(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
    ): AppResult<Unit, VehicleError> {
        val (result, endedAssignment) =
            tx.transactional {
                setTenantCompanyIdInCurrentTransaction(companyId)
                requireAdminAccess(adminUserId, companyId)?.let {
                    return@transactional AppResult.Error(it) to null
                }

                val existing =
                    vehicleRepository.findByIdForUpdate(vehicleId)
                        ?: return@transactional AppResult.Error(VehicleError.VEHICLE_NOT_FOUND) to null
                if (existing.companyId != companyId) {
                    return@transactional AppResult.Error(VehicleError.VEHICLE_NOT_FOUND) to null
                }

                // Already archived: a clean no-op success — nothing left to do, since an archived
                // vehicle can never gain a new active assignment (see VehicleAssignmentError.
                // VEHICLE_ARCHIVED in link()), so there's nothing to force-end a second time either.
                if (existing.archivedAt != null) return@transactional AppResult.Success(Unit) to null

                // Defer both sync events until the assignment state and vehicle archive are complete.
                // The batch acquires per-user sync locks in stable user-id order, avoiding lock
                // inversion with other multi-user mutations such as company deletion.
                val endedAssignment =
                    when (val assignmentResult = endActiveAssignmentBeforeArchive(vehicleId, companyId)) {
                        is AppResult.Error -> return@transactional assignmentResult to null
                        is AppResult.Success -> assignmentResult.data
                    }

                check(vehicleRepository.archive(vehicleId)) {
                    "Vehicle archive failed after the company row was locked"
                }
                val memberUserIds = membershipRepository.findUserIdsForCompany(companyId)
                val syncChanges =
                    buildList {
                        endedAssignment?.let { assignment ->
                            addAll(
                                SyncChange.forUsers(
                                    userIds = memberUserIds + assignment.vendorUserId,
                                    entityType = SyncEntityType.VEHICLE_ASSIGNMENT,
                                    entityId = assignment.id,
                                    operation = SyncOperation.UPSERT,
                                ),
                            )
                        }
                        addAll(
                            SyncChange.forUsers(
                                userIds = memberUserIds,
                                entityType = SyncEntityType.VEHICLE,
                                entityId = vehicleId,
                                operation = SyncOperation.UPSERT,
                            ),
                        )
                    }
                syncService.recordChanges(syncChanges)

                AppResult.Success(Unit) to endedAssignment
            }

        if (result is AppResult.Success) {
            endedAssignment?.let {
                vehicleAssignmentService.notifyEndedAssignments(
                    listOf(it),
                )
            }
        }
        return result
    }

    private suspend fun endActiveAssignmentBeforeArchive(
        vehicleId: Long,
        companyId: Long,
    ): AppResult<VehicleAssignment?, VehicleError> {
        val activeAssignment =
            vehicleAssignmentService.findActiveForVehicle(vehicleId)
                ?: return AppResult.Success(null)
        val endedAssignment =
            vehicleAssignmentService.endActiveAssignmentForVendorInCompany(activeAssignment.vendorUserId, companyId)
        if (endedAssignment != null) return AppResult.Success(endedAssignment)

        // A concurrent link may have changed the assignment while this vehicle was being archived.
        val remainingAssignment =
            vehicleAssignmentService.findActiveForVehicle(vehicleId) ?: return AppResult.Success(null)
        val retriedAssignment =
            vehicleAssignmentService.endActiveAssignmentForVendorInCompany(remainingAssignment.vendorUserId, companyId)
        return retriedAssignment?.let { AppResult.Success(it) }
            ?: AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
    }

    @Suppress("ReturnCount")
    override suspend fun uploadVehiclePicture(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        file: Path,
    ): AppResult<Vehicle, VehicleError> {
        val precheckError =
            tx.transactional {
                setTenantCompanyIdInCurrentTransaction(companyId)
                checkCanUploadPicture(adminUserId, companyId, vehicleId)
            }
        precheckError?.let { return AppResult.Error(it) }

        virusScanner.scan(file).toVehicleErrorOrNull()?.let { return AppResult.Error(it) }

        val sanitized =
            when (val result = imageSanitizer.sanitize(file)) {
                is AppResult.Error -> return AppResult.Error(VehicleError.INVALID_IMAGE)
                is AppResult.Success -> result.data
            }

        val newStorageKey = pictureStorageKey(vehicleId, UUID.randomUUID())
        imageStorage.store(newStorageKey, sanitized.bytes)

        // Keep the new key if the transaction throws: a lost commit response makes it impossible
        // to know whether the database now points at this object.
        val (result, previousStorageKey) =
            runSuspendCatching {
                persistUploadedPicture(
                    adminUserId = adminUserId,
                    companyId = companyId,
                    vehicleId = vehicleId,
                    newStorageKey = newStorageKey,
                )
            }.foldSuspend(
                onSuccess = { it },
                onError = { failure ->
                    deletePictureKeyIfUnreferenced(companyId, vehicleId, newStorageKey)
                    throw failure
                },
            )

        if (result is AppResult.Success) {
            if (previousStorageKey != null && previousStorageKey != newStorageKey) {
                imageStorage.deleteBestEffort(listOf(previousStorageKey))
            }
        } else {
            imageStorage.deleteBestEffort(listOf(newStorageKey))
        }
        return result
    }

    private suspend fun persistUploadedPicture(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        newStorageKey: String,
    ): Pair<AppResult<Vehicle, VehicleError>, String?> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            checkCanUploadPicture(adminUserId, companyId, vehicleId)?.let {
                return@transactional AppResult.Error(it) to null
            }
            val existing =
                vehicleRepository.findByIdForUpdate(vehicleId)
                    ?: return@transactional AppResult.Error(VehicleError.VEHICLE_NOT_FOUND) to null
            val previousStorageKey = existing.pictureStorageKey
            val updated =
                vehicleRepository.updatePictureUrl(
                    vehicleId = vehicleId,
                    pictureUrl = pictureRoute(vehicleId),
                    pictureStorageKey = newStorageKey,
                ) ?: return@transactional AppResult.Error(VehicleError.VEHICLE_NOT_FOUND) to null
            syncService.recordChanges(
                SyncChange.forUsers(
                    userIds = membershipRepository.findUserIdsForCompany(companyId),
                    entityType = SyncEntityType.VEHICLE,
                    entityId = vehicleId,
                    operation = SyncOperation.UPSERT,
                ),
            )
            AppResult.Success(updated) to previousStorageKey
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
        if (currentStorageKey != storageKey) imageStorage.deleteBestEffort(listOf(storageKey))
    }

    override suspend fun getVehiclePicture(vehicleId: Long): AppResult<ByteArray, VehicleError> =
        readPictureForVehicle(findVehicle(vehicleId), vehicleId)

    override suspend fun getVehiclePictureForViewer(
        viewerUserId: Long,
        vehicleId: Long,
    ): AppResult<VehiclePicture, VehicleError> =
        findVehicleForViewer(viewerUserId, vehicleId).foldSuspend(
            onSuccess = { vehicle ->
                val bytes =
                    if (vehicle.pictureUrl == pictureRoute(vehicleId)) {
                        vehicle.pictureStorageKey?.let { imageStorage.read(it) }
                    } else {
                        null
                    }
                bytes?.let { AppResult.Success(VehiclePicture(bytes = it, version = vehicle.version)) }
                    ?: AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
            },
            onError = { error -> AppResult.Error(error) },
        )

    private suspend fun readPictureForVehicle(
        vehicleResult: AppResult<Vehicle, VehicleError>,
        vehicleId: Long,
    ): AppResult<ByteArray, VehicleError> =
        vehicleResult.foldSuspend(
            onSuccess = { vehicle ->
                val bytes =
                    if (vehicle.pictureUrl == pictureRoute(vehicleId)) {
                        vehicle.pictureStorageKey?.let { imageStorage.read(it) }
                    } else {
                        null
                    }
                bytes?.let { AppResult.Success(it) } ?: AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
            },
            onError = { error -> AppResult.Error(error) },
        )

    private suspend fun checkCanUploadPicture(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
    ): VehicleError? {
        requireAdminAccess(adminUserId, companyId)?.let { return it }

        val existing = vehicleRepository.findByIdForUpdate(vehicleId) ?: return VehicleError.VEHICLE_NOT_FOUND
        return VehicleError.VEHICLE_NOT_FOUND.takeIf { existing.companyId != companyId || existing.archivedAt != null }
    }

    private suspend fun requireAdminAccess(
        adminUserId: Long,
        companyId: Long,
    ): VehicleError? {
        if (companyRepository.findByIdForUpdate(companyId) == null) return VehicleError.NOT_A_MEMBER

        return when (membershipRepository.requireAdminMembership(companyId, adminUserId)) {
            MembershipCheck.NotAMember -> VehicleError.NOT_A_MEMBER
            MembershipCheck.NotAdmin -> VehicleError.NOT_ADMIN
            is MembershipCheck.Admin -> null
        }
    }
}

private fun VirusScanResult.toVehicleErrorOrNull(): VehicleError? =
    when (this) {
        VirusScanResult.Clean -> null
        is VirusScanResult.Infected -> VehicleError.INVALID_IMAGE
        VirusScanResult.Unavailable -> VehicleError.VIRUS_SCANNER_UNAVAILABLE
    }
