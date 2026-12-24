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
import com.mozgobolt.core.domain.media.MediaDeletionOutboxRepository
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.MAX_ALLOWED_PAGE_SIZE
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.security.VirusScanner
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
import com.mozgobolt.feature.vehicle.domain.model.PictureUrl
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehiclePicture
import com.mozgobolt.feature.vehicle.domain.model.VehiclePictureResult
import com.mozgobolt.feature.vehicle.domain.model.VehicleUpdate
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import java.nio.file.Path

@Suppress("LongParameterList")
class VehicleServiceI(
    private val companyRepository: CompanyRepository,
    private val vehicleRepository: VehicleRepository,
    private val membershipRepository: CompanyMembershipRepository,
    private val vehicleAssignmentService: VehicleAssignmentService,
    private val syncService: SyncService,
    imageSanitizer: ImageSanitizer,
    virusScanner: VirusScanner,
    imageStorage: ImageStorage,
    private val tx: TransactionalRunner,
    private val mediaDeletionOutboxRepository: MediaDeletionOutboxRepository,
    private val vehicleLocationHub: VehicleLocationHub? = null,
    private val allowedPictureHosts: Set<String> = emptySet(),
) : VehicleService {
    private val patchUpdater =
        VehiclePatchUpdater(
            vehicleRepository = vehicleRepository,
            membershipRepository = membershipRepository,
            syncService = syncService,
            mediaDeletionOutboxRepository = mediaDeletionOutboxRepository,
            tx = tx,
            requireAdminAccess = ::requireAdminAccess,
            allowedPictureHosts = allowedPictureHosts,
        )

    private val pictureService =
        VehiclePictureService(
            vehicleRepository = vehicleRepository,
            membershipRepository = membershipRepository,
            syncService = syncService,
            media =
                VehicleMediaPorts(
                    imageSanitizer = imageSanitizer,
                    virusScanner = virusScanner,
                    imageStorage = imageStorage,
                    mediaDeletionOutboxRepository = mediaDeletionOutboxRepository,
                ),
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

    override suspend fun canUploadPicture(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        expectedVersion: Long?,
    ): VehicleError? = pictureService.canUploadPicture(adminUserId, companyId, vehicleId, expectedVersion)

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
        val validatedPictureUrl =
            pictureUrl?.let { raw ->
                PictureUrl.parseExternal(raw, allowedPictureHosts)?.value
                    ?: return AppResult.Error(VehicleError.INVALID_IMAGE)
            }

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
                    pictureUrl = validatedPictureUrl,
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
                archiveVehicleInTransaction(adminUserId, companyId, vehicleId)
            }

        if (result is AppResult.Success) {
            endedAssignment?.let {
                vehicleAssignmentService.notifyEndedAssignments(listOf(it))
            }
        }
        return result
    }

    @Suppress("ReturnCount")
    private suspend fun archiveVehicleInTransaction(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
    ): Pair<AppResult<Unit, VehicleError>, VehicleAssignment?> {
        setTenantCompanyIdInCurrentTransaction(companyId)
        requireAdminAccess(adminUserId, companyId)?.let {
            return AppResult.Error(it) to null
        }

        val existing =
            vehicleRepository.findByIdForUpdate(vehicleId)
                ?: return AppResult.Error(VehicleError.VEHICLE_NOT_FOUND) to null
        if (existing.companyId != companyId) {
            return AppResult.Error(VehicleError.VEHICLE_NOT_FOUND) to null
        }
        if (existing.archivedAt != null) return AppResult.Success(Unit) to null

        val endedAssignment =
            when (val assignmentResult = endActiveAssignmentBeforeArchive(vehicleId, companyId)) {
                is AppResult.Error -> return assignmentResult to null
                is AppResult.Success -> assignmentResult.data
            }

        check(vehicleRepository.archive(vehicleId)) {
            "Vehicle archive failed after the company row was locked"
        }
        existing.pictureStorageKey?.let { storageKey ->
            mediaDeletionOutboxRepository.enqueue(listOf(storageKey))
        }
        val memberUserIds = membershipRepository.findUserIdsForCompany(companyId)
        syncService.recordChanges(
            buildArchiveSyncChanges(
                vehicleId = vehicleId,
                memberUserIds = memberUserIds,
                endedAssignment = endedAssignment,
            ),
        )
        return AppResult.Success(Unit) to endedAssignment
    }

    private fun buildArchiveSyncChanges(
        vehicleId: Long,
        memberUserIds: List<Long>,
        endedAssignment: VehicleAssignment?,
    ): List<SyncChange> =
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

    override suspend fun uploadVehiclePicture(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        file: Path,
        expectedVersion: Long?,
    ): AppResult<Vehicle, VehicleError> =
        pictureService.uploadVehiclePicture(
            adminUserId = adminUserId,
            companyId = companyId,
            vehicleId = vehicleId,
            file = file,
            expectedVersion = expectedVersion,
        )

    override suspend fun getVehiclePictureForViewer(
        viewerUserId: Long,
        vehicleId: Long,
    ): AppResult<VehiclePicture, VehicleError> =
        pictureService.getVehiclePictureForViewer(
            viewerUserId = viewerUserId,
            vehicleId = vehicleId,
            findVehicleForViewer = ::findVehicleForViewer,
        )

    override suspend fun getVehiclePictureForViewer(
        viewerUserId: Long,
        vehicleId: Long,
        isNotModified: (Long) -> Boolean,
    ): AppResult<VehiclePictureResult, VehicleError> =
        pictureService.getVehiclePictureForViewer(
            viewerUserId = viewerUserId,
            vehicleId = vehicleId,
            findVehicleForViewer = ::findVehicleForViewer,
            isNotModified = isNotModified,
        )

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
