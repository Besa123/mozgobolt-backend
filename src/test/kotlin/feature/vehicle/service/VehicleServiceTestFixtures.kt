/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.service

import com.mozgobolt.core.data.media.FakeMediaDeletionOutboxRepository
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.media.ImageSanitizer
import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.media.MediaDeletionOutboxRepository
import com.mozgobolt.core.domain.media.SanitizedImage
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.JoinedAtIdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.pageResultFromOversized
import com.mozgobolt.core.domain.security.VirusScanResult
import com.mozgobolt.core.domain.security.VirusScanner
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.company.domain.model.Company
import com.mozgobolt.feature.company.domain.model.CompanyMembership
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.NoOpLegalHoldChecker
import com.mozgobolt.feature.compliance.domain.UserRestrictionChecker
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.model.UpdateVehiclePictureWithConsent
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

internal class FakeVehicleRepository : VehicleRepository {
    private val vehiclesById = mutableMapOf<Long, Vehicle>()
    private var nextId = 1L

    override suspend fun create(
        companyId: Long,
        label: String,
        licensePlate: String,
        pictureUrl: String?,
    ): Vehicle? {
        if (vehiclesById.values.any { it.companyId == companyId && it.licensePlate == licensePlate }) return null
        val vehicle =
            Vehicle(
                id = nextId++,
                companyId = companyId,
                label = label,
                licensePlate = licensePlate,
                pictureUrl = pictureUrl,
                createdAt = Instant.now(),
            )
        vehiclesById[vehicle.id] = vehicle
        return vehicle
    }

    override suspend fun findById(vehicleId: Long): Vehicle? = vehiclesById[vehicleId]

    override suspend fun findByIdForUpdate(vehicleId: Long): Vehicle? = findById(vehicleId)

    override suspend fun findAllByCompany(companyId: Long): List<Vehicle> =
        vehiclesById.values.filter { it.companyId == companyId && it.archivedAt == null }

    override suspend fun findPageByCompany(
        companyId: Long,
        limit: Int,
        cursor: IdKeysetCursor?,
    ): PageResult<Vehicle> {
        val matching =
            vehiclesById.values
                .filter { it.companyId == companyId && it.archivedAt == null && (cursor == null || it.id > cursor.id) }
                .sortedBy(Vehicle::id)
                .take(limit + 1)
        return pageResultFromOversized(matching, limit)
    }

    override suspend fun findAllIdsByCompany(companyId: Long): List<Long> =
        vehiclesById.values
            .filter { it.companyId == companyId }
            .map(Vehicle::id)
            .sorted()

    override suspend fun findByCompanyAndPlate(
        companyId: Long,
        licensePlate: String,
    ): Vehicle? = vehiclesById.values.find { it.companyId == companyId && it.licensePlate == licensePlate }

    override suspend fun updateDetails(
        vehicleId: Long,
        companyId: Long,
        licensePlate: String,
        pictureUrl: String?,
        pictureStorageKey: String?,
        expectedVersion: Long,
    ): Vehicle? {
        val existing = vehiclesById[vehicleId] ?: return null
        val notInEditableState = existing.companyId != companyId || existing.archivedAt != null
        if (notInEditableState || existing.version != expectedVersion) {
            return null
        }
        val updated =
            existing.copy(
                licensePlate = licensePlate,
                pictureUrl = pictureUrl,
                pictureStorageKey = pictureStorageKey,
                version = expectedVersion + 1L,
            )
        vehiclesById[vehicleId] = updated
        return updated
    }

    override suspend fun archive(vehicleId: Long): Boolean {
        val existing = vehiclesById[vehicleId] ?: return false
        if (existing.archivedAt != null) return false
        vehiclesById[vehicleId] = existing.copy(archivedAt = Instant.now())
        return true
    }

    override suspend fun updatePictureUrl(
        vehicleId: Long,
        pictureUrl: String?,
        pictureStorageKey: String?,
        expectedVersion: Long?,
    ): Vehicle? {
        val existing = vehiclesById[vehicleId] ?: return null
        if (expectedVersion != null && existing.version != expectedVersion) return null
        val updated =
            existing.copy(
                pictureUrl = pictureUrl,
                pictureStorageKey = pictureStorageKey,
                version = existing.version + 1L,
            )
        vehiclesById[vehicleId] = updated
        return updated
    }

    override suspend fun updatePictureWithConsent(update: UpdateVehiclePictureWithConsent): Vehicle? {
        val existing = vehiclesById[update.vehicleId] ?: return null
        if (update.expectedVersion != null && existing.version != update.expectedVersion) return null
        val updated =
            existing.copy(
                pictureUrl = update.pictureUrl,
                pictureStorageKey = update.pictureStorageKey,
                photoConsentAttestedAt = update.photoConsentAttestedAt,
                photoConsentAttestedByUserId = update.photoConsentAttestedByUserId,
                version = existing.version + 1L,
            )
        vehiclesById[update.vehicleId] = updated
        return updated
    }

    override suspend fun clearPhotoConsentAttestedBy(userId: Long): Int {
        var updated = 0
        vehiclesById.replaceAll { _, vehicle ->
            if (vehicle.photoConsentAttestedByUserId == userId) {
                updated++
                vehicle.copy(photoConsentAttestedByUserId = null)
            } else {
                vehicle
            }
        }
        return updated
    }

    fun setQuarantinedAt(
        vehicleId: Long,
        quarantinedAt: Instant?,
    ) {
        val existing = vehiclesById[vehicleId] ?: return
        vehiclesById[vehicleId] =
            existing.copy(
                quarantinedAt = quarantinedAt,
                quarantineReasonCode = quarantinedAt?.let { "DSA_ART16" },
            )
    }
}

internal class FakeCompanyMembershipRepository : CompanyMembershipRepository {
    private val memberships = mutableListOf<CompanyMembership>()
    private var nextId = 1L

    fun seed(
        companyId: Long,
        userId: Long,
        role: CompanyRole,
    ) {
        memberships += CompanyMembership(nextId++, companyId, userId, role, Instant.now())
    }

    override suspend fun addIfAbsent(
        companyId: Long,
        userId: Long,
        role: CompanyRole,
    ) = error("not exercised by this test")

    override suspend fun find(
        companyId: Long,
        userId: Long,
    ): CompanyMembership? = memberships.find { it.companyId == companyId && it.userId == userId }

    override suspend fun findAllForCompany(companyId: Long) = error("not exercised by this test")

    override suspend fun findPageForCompany(
        companyId: Long,
        limit: Int,
        cursor: JoinedAtIdKeysetCursor?,
    ) = error("not exercised by this test")

    override suspend fun findUserIdsForCompany(
        companyId: Long,
        role: CompanyRole?,
    ): List<Long> =
        memberships
            .filter { it.companyId == companyId && (role == null || it.role == role) }
            .map(CompanyMembership::userId)

    override suspend fun findCompanySummariesForUser(userId: Long) = error("not exercised by this test")

    override suspend fun findCompanySummariesPageForUser(
        userId: Long,
        limit: Int,
        cursor: JoinedAtIdKeysetCursor?,
    ) = error("not exercised by this test")

    override suspend fun countAdmins(companyId: Long) = error("not exercised by this test")

    override suspend fun updateRole(
        companyId: Long,
        userId: Long,
        role: CompanyRole,
    ) = error("not exercised by this test")

    override suspend fun remove(
        companyId: Long,
        userId: Long,
    ) = error("not exercised by this test")
}

internal class FakeVehicleAssignmentService : VehicleAssignmentService {
    private var activeAssignment: VehicleAssignment? = null
    private var activeAssignmentCompanyId: Long? = null
    private var failEndingActiveAssignment = false
    val notifiedEndedAssignments = mutableListOf<VehicleAssignment>()

    var endActiveAssignmentForVendorInCompanyCallCount = 0
        private set

    fun seedActiveAssignment(
        companyId: Long,
        vehicleId: Long,
        vendorUserId: Long,
        sharesLocationWithCustomers: Boolean = false,
        trackingPaused: Boolean = false,
        driverContactSharingEnabled: Boolean = false,
    ) {
        activeAssignment =
            VehicleAssignment(
                id = 1,
                vehicleId = vehicleId,
                vendorUserId = vendorUserId,
                startedAt = Instant.now(),
                locationSharingConsentedAt = Instant.EPOCH.takeIf { sharesLocationWithCustomers },
                trackingPaused = trackingPaused,
                driverContactSharingEnabled = driverContactSharingEnabled,
            )
        activeAssignmentCompanyId = companyId
    }

    fun failEndingActiveAssignment() {
        failEndingActiveAssignment = true
    }

    override suspend fun link(
        vendorUserId: Long,
        vehicleId: Long,
        sessionFamilyId: String,
        shareLocationWithCustomers: Boolean,
        expectedCurrentAssignmentId: Long?,
        actorCapacity: DriverActorCapacity,
        driverContactSharingEnabled: Boolean,
    ) = error("not exercised by this test")

    override suspend fun unlink(
        vendorUserId: Long,
        vehicleId: Long,
    ) = error("not exercised by this test")

    override suspend fun endActiveAssignment(
        adminUserId: Long,
        vehicleId: Long,
    ): AppResult<Unit, VehicleAssignmentError> = error("not exercised by this test")

    override suspend fun endActiveAssignmentForVendorInCompany(
        vendorUserId: Long,
        companyId: Long,
    ): VehicleAssignment? {
        endActiveAssignmentForVendorInCompanyCallCount++
        val active = activeAssignment?.takeIf { it.vendorUserId == vendorUserId } ?: return null
        if (activeAssignmentCompanyId != companyId || failEndingActiveAssignment) return null

        activeAssignment = null
        activeAssignmentCompanyId = null
        return active
    }

    override suspend fun endAllActiveAssignmentsForCompany(companyId: Long) = error("not exercised by this test")

    override suspend fun findAllForCompany(companyId: Long) = error("not exercised by this test")

    override fun notifyEndedAssignments(assignments: List<VehicleAssignment>) {
        notifiedEndedAssignments += assignments
    }

    override suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment? =
        activeAssignment?.takeIf { it.vendorUserId == vendorUserId }

    override suspend fun findActiveDetailsForVendor(
        vendorUserId: Long,
        sessionFamilyId: String?,
    ): ActiveVehicleAssignment? = error("not exercised by this test")

    override suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment? =
        activeAssignment?.takeIf { it.vehicleId == vehicleId }
}

internal class FakeVehicleCompanyRepository : CompanyRepository {
    override suspend fun create(
        name: String,
        inviteCode: String,
    ): Company = error("not exercised by this test")

    override suspend fun findByInviteCode(inviteCode: String): Company? = error("not exercised by this test")

    override suspend fun findById(companyId: Long): Company = fakeCompany(companyId)

    override suspend fun findByIdForUpdate(companyId: Long): Company = fakeCompany(companyId)

    override suspend fun rename(
        companyId: Long,
        newName: String,
        expectedVersion: Long,
    ): Company? = error("not exercised by this test")

    override suspend fun updateInviteCode(
        companyId: Long,
        newInviteCode: String,
    ): Company? = error("not exercised by this test")

    override suspend fun incrementVersion(companyId: Long) = error("not exercised by this test")

    override suspend fun delete(companyId: Long): Boolean = error("not exercised by this test")

    private fun fakeCompany(companyId: Long) =
        Company(
            id = companyId,
            name = "Company $companyId",
            inviteCode = "INVITE-$companyId",
            createdAt = Instant.EPOCH,
        )
}

/** One fixture class, plain properties, no destructuring — mirrors CompanyServiceTestFixtures'
 * CompanyServiceFixture shape rather than a positional tuple, so adding a new fake later never
 * breaks an existing test's destructuring arity. */
internal data class VehicleServiceFixture(
    val companyRepository: FakeVehicleCompanyRepository = FakeVehicleCompanyRepository(),
    val membershipRepository: FakeCompanyMembershipRepository = FakeCompanyMembershipRepository(),
    val vehicleRepository: FakeVehicleRepository = FakeVehicleRepository(),
    val vehicleAssignmentService: FakeVehicleAssignmentService = FakeVehicleAssignmentService(),
    val syncService: FakeSyncService = FakeSyncService(),
    val imageSanitizer: ImageSanitizer = FakeImageSanitizer(),
    val virusScanner: FakeVirusScanner = FakeVirusScanner(),
    val imageStorage: ImageStorage = FakeImageStorage(),
    val mediaDeletionOutboxRepository: MediaDeletionOutboxRepository = FakeMediaDeletionOutboxRepository(),
    val vehicleLocationHub: VehicleLocationHub = NoOpVehicleLocationHub(),
    val userRestrictionChecker: UserRestrictionChecker = UserRestrictionChecker { false },
    val clock: java.time.Clock = java.time.Clock.systemUTC(),
    val legalHoldChecker: LegalHoldChecker = NoOpLegalHoldChecker,
) {
    val service =
        VehicleServiceI(
            companyRepository = companyRepository,
            vehicleRepository = vehicleRepository,
            membershipRepository = membershipRepository,
            vehicleAssignmentService = vehicleAssignmentService,
            syncService = syncService,
            imageSanitizer = imageSanitizer,
            virusScanner = virusScanner,
            imageStorage = imageStorage,
            tx = NoopTransactionalRunner(),
            mediaDeletionOutboxRepository = mediaDeletionOutboxRepository,
            vehicleLocationHub = vehicleLocationHub,
            userRestrictionChecker = userRestrictionChecker,
            clock = clock,
            legalHoldChecker = legalHoldChecker,
        )
}

internal class FakeImageSanitizer(
    private val result: AppResult<SanitizedImage, com.mozgobolt.core.domain.media.ImageSanitizationError> =
        AppResult.Success(SanitizedImage(bytes = byteArrayOf(1), width = 1, height = 1, contentType = "image/jpeg")),
) : ImageSanitizer {
    override suspend fun sanitize(file: Path) = result
}

internal class FakeVirusScanner(
    private val result: VirusScanResult = VirusScanResult.Clean,
) : VirusScanner {
    override suspend fun scan(file: Path) = result
}

internal suspend fun <T> withTempUploadFile(
    bytes: ByteArray = byteArrayOf(1),
    block: suspend (Path) -> T,
): T {
    val file = Files.createTempFile("vehicle-upload-test-", ".tmp")
    return try {
        Files.write(file, bytes)
        block(file)
    } finally {
        Files.deleteIfExists(file)
    }
}

internal class FakeImageStorage : ImageStorage {
    val stored = mutableMapOf<String, ByteArray>()

    override suspend fun store(
        key: String,
        bytes: ByteArray,
    ) {
        stored[key] = bytes
    }

    override suspend fun read(key: String): ByteArray? = stored[key]

    override suspend fun deleteKeys(keys: List<String>): Set<String> {
        keys.forEach(stored::remove)
        return emptySet()
    }

    override suspend fun deleteBestEffort(keys: List<String>) {
        deleteKeys(keys)
    }
}
