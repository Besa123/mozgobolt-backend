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
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.domain.requireAdminMembership
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.NoOpLegalHoldChecker
import com.mozgobolt.feature.compliance.domain.UserRestrictionChecker
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.vehicle.domain.LiveVehicleQueryService
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.VehicleService
import com.mozgobolt.feature.vehicle.domain.model.CompanyVehiclesPage
import com.mozgobolt.feature.vehicle.domain.model.LiveVehicleDetails
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehiclePicture
import com.mozgobolt.feature.vehicle.domain.model.VehiclePictureResult
import com.mozgobolt.feature.vehicle.domain.model.VehicleUpdate
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import java.nio.file.Path
import java.time.Clock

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
    private val userRestrictionChecker: UserRestrictionChecker = UserRestrictionChecker { false },
    private val clock: Clock = Clock.systemUTC(),
    private val legalHoldChecker: LegalHoldChecker = NoOpLegalHoldChecker,
) : VehicleService,
    LiveVehicleQueryService {
    private val patchUpdater =
        VehiclePatchUpdater(
            vehicleRepository = vehicleRepository,
            membershipRepository = membershipRepository,
            syncService = syncService,
            mediaDeletionOutboxRepository = mediaDeletionOutboxRepository,
            tx = tx,
            requireAdminAccess = ::requireAdminAccess,
        )

    private val pictureHandler =
        VehiclePictureHandler(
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
            clock = clock,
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
    ): VehicleError? = pictureHandler.canUploadPicture(adminUserId, companyId, vehicleId, expectedVersion)

    override suspend fun createVehicle(
        adminUserId: Long,
        companyId: Long,
        label: String,
        licensePlate: String,
        pictureUrl: String?,
    ): AppResult<Vehicle, VehicleError> {
        if (pictureUrl != null) {
            return AppResult.Error(VehicleError.INVALID_IMAGE)
        }
        val trimmedLabel = label.trim()
        val trimmedPlate = licensePlate.trim()

        return tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            requireAdminAccess(adminUserId, companyId)?.let { return@transactional AppResult.Error(it) }

            val vehicle =
                vehicleRepository.create(
                    companyId = companyId,
                    label = trimmedLabel,
                    licensePlate = trimmedPlate,
                    pictureUrl = null,
                )
            if (vehicle == null) {
                AppResult.Error(VehicleError.LICENSE_PLATE_TAKEN)
            } else {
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
    ): AppResult<PageResult<Vehicle>, VehicleError> =
        listCompanyVehiclesWithRole(userId, companyId, maxPageSize, cursor).map { it.vehicles }

    override suspend fun listCompanyVehiclesWithRole(
        userId: Long,
        companyId: Long,
        maxPageSize: Int,
        cursor: IdKeysetCursor?,
    ): AppResult<CompanyVehiclesPage, VehicleError> {
        val boundedLimit = maxPageSize.coerceIn(1, MAX_ALLOWED_PAGE_SIZE)
        return tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            val membership =
                membershipRepository.find(companyId, userId)
                    ?: return@transactional AppResult.Error(VehicleError.NOT_A_MEMBER)

            AppResult.Success(
                CompanyVehiclesPage(
                    vehicles = vehicleRepository.findPageByCompany(companyId, boundedLimit, cursor),
                    callerRole = membership.role,
                ),
            )
        }
    }

    override suspend fun findCallerCompanyRole(
        userId: Long,
        companyId: Long,
    ): CompanyRole? =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            membershipRepository.find(companyId, userId)?.role
        }

    override suspend fun findVehicle(vehicleId: Long): AppResult<Vehicle, VehicleError> =
        tx.transactional {
            setSystemRlsScopeInCurrentTransaction()
            val vehicle = vehicleRepository.findById(vehicleId)
            if (vehicle == null || !vehicle.isVisible) {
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
            if (isCompanyMember) {
                AppResult.Success(vehicle)
            } else {
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
            }
        }

    override suspend fun findLiveVehicleByAlias(
        alias: String,
        codec: LiveVehicleAliasCodec,
    ): AppResult<LiveVehicleDetails, VehicleError> {
        val vehicleId =
            vehicleLocationHub?.resolveActiveVehicleIdByAlias(alias, codec)
                ?: return AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
        return tx.transactional {
            loadLiveVehicleDetails(vehicleId)
        }
    }

    override suspend fun getLiveVehiclePictureByAlias(
        alias: String,
        codec: LiveVehicleAliasCodec,
        isNotModified: (Long) -> Boolean,
    ): AppResult<VehiclePictureResult, VehicleError> =
        findLiveVehicleByAlias(alias, codec).flatMapSuspend { details ->
            pictureHandler.readVehiclePicture(
                vehicle = details.vehicle,
                vehicleId = details.vehicle.id,
                isNotModified = isNotModified,
            )
        }

    private suspend fun loadLiveVehicleDetails(vehicleId: Long): AppResult<LiveVehicleDetails, VehicleError> {
        setSystemRlsScopeInCurrentTransaction()
        val vehicle =
            vehicleRepository.findById(vehicleId)?.takeIf { it.isVisible }
                ?: return AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
        val assignment =
            findPublicActiveAssignment(vehicleId)
                ?: return AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
        val company = companyRepository.findById(vehicle.companyId)
        return if (company == null) {
            AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
        } else {
            AppResult.Success(
                LiveVehicleDetails(
                    vehicle = vehicle,
                    companyName = company.name,
                    assignment = assignment,
                ),
            )
        }
    }

    private suspend fun findPublicActiveAssignment(vehicleId: Long): VehicleAssignment? {
        val assignment = vehicleAssignmentService.findActiveForVehicle(vehicleId) ?: return null
        val isPublic =
            assignment.sharesLocationWithCustomers &&
                !assignment.trackingPaused &&
                !userRestrictionChecker.isProcessingRestricted(assignment.vendorUserId)
        return assignment.takeIf { isPublic }
    }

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

    private suspend fun lockArchiveTarget(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
    ): AppResult<Vehicle, VehicleError> {
        requireAdminAccess(adminUserId, companyId)?.let { return AppResult.Error(it) }
        val existing = vehicleRepository.findByIdForUpdate(vehicleId)
        return if (existing == null || existing.companyId != companyId) {
            AppResult.Error(VehicleError.VEHICLE_NOT_FOUND)
        } else {
            AppResult.Success(existing)
        }
    }

    private suspend fun archiveVehicleInTransaction(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
    ): Pair<AppResult<Unit, VehicleError>, VehicleAssignment?> {
        setTenantCompanyIdInCurrentTransaction(companyId)
        val existing =
            when (val target = lockArchiveTarget(adminUserId, companyId, vehicleId)) {
                is AppResult.Error -> return target to null
                is AppResult.Success -> target.data
            }
        if (existing.archivedAt != null) return AppResult.Success(Unit) to null

        return when (val assignmentResult = endActiveAssignmentBeforeArchive(vehicleId, companyId)) {
            is AppResult.Error -> {
                assignmentResult to null
            }

            is AppResult.Success -> {
                completeVehicleArchive(
                    existing = existing,
                    companyId = companyId,
                    vehicleId = vehicleId,
                    endedAssignment = assignmentResult.data,
                )
            }
        }
    }

    private suspend fun completeVehicleArchive(
        existing: Vehicle,
        companyId: Long,
        vehicleId: Long,
        endedAssignment: VehicleAssignment?,
    ): Pair<AppResult<Unit, VehicleError>, VehicleAssignment?> {
        check(vehicleRepository.archive(vehicleId)) {
            "Vehicle archive failed after the company row was locked"
        }
        val shouldPreserveMedia =
            existing.isQuarantined ||
                legalHoldChecker.hasActiveHoldForVehicle(vehicleId) ||
                legalHoldChecker.hasActiveHoldForCompany(companyId)
        if (!shouldPreserveMedia) {
            existing.pictureStorageKey?.let { storageKey ->
                mediaDeletionOutboxRepository.enqueue(listOf(storageKey))
            }
        }
        val memberUserIds = membershipRepository.findUserIdsForCompany(companyId)
        val adminUserIds = membershipRepository.findUserIdsForCompany(companyId, CompanyRole.ADMIN)
        syncService.recordChanges(
            buildArchiveSyncChanges(
                vehicleId = vehicleId,
                memberUserIds = memberUserIds,
                adminUserIds = adminUserIds,
                endedAssignment = endedAssignment,
            ),
        )
        return AppResult.Success(Unit) to endedAssignment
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
        pictureHandler.uploadVehiclePicture(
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
        pictureHandler.getVehiclePictureForViewer(
            viewerUserId = viewerUserId,
            vehicleId = vehicleId,
            findVehicleForViewer = ::findVehicleForViewer,
        )

    override suspend fun getVehiclePictureForViewer(
        viewerUserId: Long,
        vehicleId: Long,
        isNotModified: (Long) -> Boolean,
    ): AppResult<VehiclePictureResult, VehicleError> =
        pictureHandler.getVehiclePictureForViewer(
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

private fun buildArchiveSyncChanges(
    vehicleId: Long,
    memberUserIds: List<Long>,
    adminUserIds: List<Long>,
    endedAssignment: VehicleAssignment?,
): List<SyncChange> =
    buildList {
        endedAssignment?.let { assignment ->
            addAll(
                SyncChange.forUsers(
                    userIds = (adminUserIds + assignment.vendorUserId).distinct(),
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
