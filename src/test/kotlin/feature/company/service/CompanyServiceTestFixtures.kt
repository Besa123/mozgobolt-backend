/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.service

import com.mozgobolt.core.data.media.FakeMediaDeletionOutboxRepository
import com.mozgobolt.core.domain.audit.SecurityAuditEntry
import com.mozgobolt.core.domain.audit.SecurityAuditLog
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.JoinedAtIdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.pageResultFromOversized
import com.mozgobolt.feature.company.domain.CompanyInviteLookup
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.company.domain.model.Company
import com.mozgobolt.feature.company.domain.model.CompanyMemberSummary
import com.mozgobolt.feature.company.domain.model.CompanyMembership
import com.mozgobolt.feature.company.domain.model.CompanyMembershipSummary
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.domain.model.CompanyUpdateFields
import com.mozgobolt.feature.companyFavorite.domain.CompanyFavoriteRepository
import com.mozgobolt.feature.companyFavorite.domain.model.CompanyFavorite
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.NoOpLegalHoldChecker
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.service.VehicleAssignmentServiceI
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEvent
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.time.Instant

/** Shared across [CompanyServiceCreateJoinTest], [CompanyServiceAdminActionsTest] and
 * [CompanyServiceMembershipRemovalTest] — split into three files purely to keep each test class a
 * manageable size; they all exercise the same [CompanyServiceI]. */
internal class FakeCompanyRepository : CompanyRepository {
    private val companiesById = mutableMapOf<Long, Company>()
    val createCalls = mutableListOf<Company>()
    val findByIdCalls = mutableListOf<Long>()
    val findByIdForUpdateCalls = mutableListOf<Long>()
    val findInviteCodeWithMemberRoleCalls = mutableListOf<Pair<Long, Long>>()
    var memberRoleLookup: suspend (companyId: Long, userId: Long) -> CompanyRole? = { _, _ -> null }
    private var nextId = 1L

    override suspend fun create(
        name: String,
        inviteCode: String,
    ): Company {
        val company = Company(id = nextId++, name = name, inviteCode = inviteCode, createdAt = Instant.now())
        companiesById[company.id] = company
        createCalls += company
        return company
    }

    override suspend fun findByInviteCode(inviteCode: String): Company? =
        companiesById.values.find { it.inviteCode == inviteCode }

    override suspend fun findById(companyId: Long): Company? {
        findByIdCalls += companyId
        return companiesById[companyId]
    }

    override suspend fun findInviteCodeWithMemberRole(
        companyId: Long,
        userId: Long,
    ): CompanyInviteLookup {
        findInviteCodeWithMemberRoleCalls += companyId to userId
        val company = companiesById[companyId] ?: return CompanyInviteLookup.CompanyNotFound
        return CompanyInviteLookup.Found(
            inviteCode = company.inviteCode,
            callerRole = memberRoleLookup(companyId, userId),
        )
    }

    override suspend fun findByIdForUpdate(companyId: Long): Company? {
        findByIdForUpdateCalls += companyId
        return companiesById[companyId]
    }

    override suspend fun rename(
        companyId: Long,
        newName: String,
        expectedVersion: Long,
    ): Company? {
        val current = companiesById[companyId] ?: return null
        if (current.version != expectedVersion) return null
        val renamed = current.copy(name = newName, version = expectedVersion + 1L)
        companiesById[companyId] = renamed
        return renamed
    }

    override suspend fun updateCompany(
        companyId: Long,
        fields: CompanyUpdateFields,
        expectedVersion: Long,
    ): Company? {
        val current = companiesById[companyId] ?: return null
        if (current.version != expectedVersion) return null
        val updated =
            current.copy(
                name = fields.name,
                legalName = fields.legalName,
                registeredSeat = fields.registeredSeat,
                taxNumber = fields.taxNumber,
                registrationNumber = fields.registrationNumber,
                commercialRegisterNumber = fields.commercialRegisterNumber,
                mozgoboltNoticeAttestedAt = fields.mozgoboltNoticeAttestedAt,
                version = expectedVersion + 1L,
            )
        companiesById[companyId] = updated
        return updated
    }

    override suspend fun updateInviteCode(
        companyId: Long,
        newInviteCode: String,
    ): Company? {
        val current = companiesById[companyId] ?: return null
        val updated = current.copy(inviteCode = newInviteCode, version = current.version + 1L)
        companiesById[companyId] = updated
        return updated
    }

    override suspend fun incrementVersion(companyId: Long) {
        val current = companiesById[companyId] ?: return
        companiesById[companyId] = current.copy(version = current.version + 1L)
    }

    override suspend fun delete(companyId: Long): Boolean = companiesById.remove(companyId) != null
}

internal class FakeCompanyFavoriteRepository : CompanyFavoriteRepository {
    private val favorites = mutableListOf<CompanyFavorite>()

    fun seed(
        userId: Long,
        companyId: Long,
    ) {
        favorites += CompanyFavorite(userId, companyId, Instant.now())
    }

    override suspend fun addIfAbsent(
        userId: Long,
        companyId: Long,
    ): CompanyFavorite? {
        if (favorites.any { it.userId == userId && it.companyId == companyId }) return null
        val favorite = CompanyFavorite(userId, companyId, Instant.now())
        favorites += favorite
        return favorite
    }

    override suspend fun remove(
        userId: Long,
        companyId: Long,
    ): Boolean = favorites.removeAll { it.userId == userId && it.companyId == companyId }

    override suspend fun findAllForUser(userId: Long): List<CompanyFavorite> = favorites.filter { it.userId == userId }

    override suspend fun findPageForUser(
        userId: Long,
        limit: Int,
        cursor: IdKeysetCursor?,
    ): PageResult<CompanyFavorite> {
        val matching =
            favorites
                .filter { it.userId == userId && (cursor == null || it.companyId > cursor.id) }
                .sortedBy(CompanyFavorite::companyId)
                .take(limit + 1)
        return pageResultFromOversized(matching, limit)
    }

    override suspend fun findUserIdsFavoritingCompany(companyId: Long): List<Long> =
        favorites.filter { it.companyId == companyId }.map { it.userId }
}

internal class FakeCompanyMembershipRepository(
    private val companyRepository: FakeCompanyRepository = FakeCompanyRepository(),
) : CompanyMembershipRepository {
    private val memberships = mutableListOf<CompanyMembership>()
    private var nextId = 1L
    var rejectNextAdd = false

    override suspend fun addIfAbsent(
        companyId: Long,
        userId: Long,
        role: CompanyRole,
    ): CompanyMembership? {
        if (rejectNextAdd) {
            rejectNextAdd = false
            return null
        }
        if (memberships.any { it.companyId == companyId && it.userId == userId }) return null
        val membership =
            CompanyMembership(
                id = nextId++,
                companyId = companyId,
                userId = userId,
                role = role,
                joinedAt = Instant.now(),
            )
        memberships += membership
        return membership
    }

    override suspend fun find(
        companyId: Long,
        userId: Long,
    ): CompanyMembership? = memberships.find { it.companyId == companyId && it.userId == userId }

    override suspend fun findAllForCompany(companyId: Long): List<CompanyMemberSummary> =
        memberships
            .filter { it.companyId == companyId }
            .sortedWith(compareBy<CompanyMembership> { it.joinedAt }.thenBy { it.id })
            .map { membership ->
                CompanyMemberSummary(
                    userId = membership.userId,
                    name = "Test User ${membership.userId}",
                    role = membership.role,
                    membershipId = membership.id,
                    joinedAt = membership.joinedAt,
                )
            }

    override suspend fun findPageForCompany(
        companyId: Long,
        limit: Int,
        cursor: JoinedAtIdKeysetCursor?,
    ): PageResult<CompanyMemberSummary> {
        val matching =
            findAllForCompany(companyId)
                .filter { member ->
                    cursor == null ||
                        member.joinedAt.isAfter(cursor.joinedAt) ||
                        (member.joinedAt == cursor.joinedAt && member.membershipId > cursor.id)
                }.take(limit + 1)
        return pageResultFromOversized(matching, limit)
    }

    override suspend fun findUserIdsForCompany(
        companyId: Long,
        role: CompanyRole?,
    ): List<Long> =
        memberships
            .filter { it.companyId == companyId && (role == null || it.role == role) }
            .map(CompanyMembership::userId)

    override suspend fun findCompanySummariesForUser(userId: Long): List<CompanyMembershipSummary> =
        memberships
            .filter { it.userId == userId }
            .sortedWith(compareBy<CompanyMembership> { it.joinedAt }.thenBy { it.id })
            .mapNotNull { membership ->
                companyRepository.findById(membership.companyId)?.let { company ->
                    CompanyMembershipSummary(
                        companyId = company.id,
                        companyName = company.name,
                        membershipRole = membership.role,
                        membershipId = membership.id,
                        joinedAt = membership.joinedAt,
                    )
                }
            }

    override suspend fun findCompanySummariesPageForUser(
        userId: Long,
        limit: Int,
        cursor: JoinedAtIdKeysetCursor?,
    ): PageResult<CompanyMembershipSummary> {
        val matching =
            findCompanySummariesForUser(userId)
                .filter { summary ->
                    cursor == null ||
                        summary.joinedAt.isAfter(cursor.joinedAt) ||
                        (summary.joinedAt == cursor.joinedAt && summary.membershipId > cursor.id)
                }.take(limit + 1)
        return pageResultFromOversized(matching, limit)
    }

    override suspend fun countAdmins(companyId: Long): Int =
        memberships.count { it.companyId == companyId && it.role == CompanyRole.ADMIN }

    override suspend fun countCompaniesForUserForUpdate(userId: Long): Int = memberships.count { it.userId == userId }

    override suspend fun updateRole(
        companyId: Long,
        userId: Long,
        role: CompanyRole,
    ) {
        val index = memberships.indexOfFirst { it.companyId == companyId && it.userId == userId }
        if (index >= 0) memberships[index] = memberships[index].copy(role = role)
    }

    override suspend fun remove(
        companyId: Long,
        userId: Long,
    ) {
        memberships.removeAll { it.companyId == companyId && it.userId == userId }
    }
}

internal class FakeVehicleRepository : VehicleRepository {
    private val vehiclesById = mutableMapOf<Long, Vehicle>()
    private var nextId = 1L

    fun seed(
        companyId: Long,
        archivedAt: Instant? = null,
    ): Vehicle {
        val vehicle =
            Vehicle(
                id = nextId++,
                companyId = companyId,
                label = "v",
                licensePlate = "PLATE-$nextId",
                pictureUrl = null,
                createdAt = Instant.now(),
                archivedAt = archivedAt,
            )
        vehiclesById[vehicle.id] = vehicle
        return vehicle
    }

    fun seedWithKey(vehicle: Vehicle) {
        vehiclesById[vehicle.id] = vehicle
    }

    override suspend fun create(
        companyId: Long,
        label: String,
        licensePlate: String,
        pictureUrl: String?,
    ) = error("not exercised by this test")

    override suspend fun findById(vehicleId: Long): Vehicle? = vehiclesById[vehicleId]

    override suspend fun findByIdForUpdate(vehicleId: Long): Vehicle? = findById(vehicleId)

    override suspend fun findAllByCompany(companyId: Long) =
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

    override suspend fun findAllIdsByCompany(companyId: Long) =
        vehiclesById.values
            .filter { it.companyId == companyId }
            .map(Vehicle::id)
            .sorted()

    override suspend fun findAllPictureStorageKeysByCompany(companyId: Long): List<String> =
        vehiclesById.values
            .filter { it.companyId == companyId }
            .mapNotNull(Vehicle::pictureStorageKey)

    override suspend fun findByCompanyAndPlate(
        companyId: Long,
        licensePlate: String,
    ) = error("not exercised by this test")

    override suspend fun updateDetails(
        vehicleId: Long,
        companyId: Long,
        licensePlate: String,
        pictureUrl: String?,
        pictureStorageKey: String?,
        expectedVersion: Long,
    ) = error("not exercised by this test")

    override suspend fun archive(vehicleId: Long) = error("not exercised by this test")

    override suspend fun updatePictureUrl(
        vehicleId: Long,
        pictureUrl: String?,
        pictureStorageKey: String?,
        expectedVersion: Long?,
    ) = error("not exercised by this test")

    override suspend fun clearPhotoConsentAttestedBy(userId: Long): Int = 0
}

internal class FakeVehicleAssignmentRepository(
    private val vehicleRepository: FakeVehicleRepository,
) : VehicleAssignmentRepository {
    private val assignments = mutableListOf<VehicleAssignment>()
    private var nextId = 1L

    fun seedActive(
        vehicleId: Long,
        vendorUserId: Long,
    ): VehicleAssignment {
        val assignment =
            VehicleAssignment(
                id = nextId++,
                vehicleId = vehicleId,
                vendorUserId = vendorUserId,
                startedAt = Instant.now(),
            )
        assignments += assignment
        return assignment
    }

    override suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment? =
        assignments.find { it.vendorUserId == vendorUserId && it.isActive }

    override suspend fun findActiveDetailsForVendor(vendorUserId: Long) = error("not exercised by this test")

    override suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment? =
        assignments.find { it.vehicleId == vehicleId && it.isActive }

    override suspend fun findAllForCompany(companyId: Long): List<VehicleAssignment> =
        assignments.filter { vehicleRepository.findById(it.vehicleId)?.companyId == companyId }

    override suspend fun findAllForVendor(vendorUserId: Long): List<VehicleAssignment> =
        assignments.filter { it.vendorUserId == vendorUserId }.sortedBy(VehicleAssignment::id)

    override suspend fun currentDatabaseTime(): Instant = Instant.now()

    override suspend fun findStaleActiveBefore(
        cutoff: Instant,
        limit: Int,
    ): List<VehicleAssignment> =
        assignments
            .filter { assignment ->
                assignment.isActive && (assignment.lastTelemetryAt ?: assignment.startedAt).isBefore(cutoff)
            }.sortedBy(VehicleAssignment::id)
            .take(limit)

    override suspend fun startAssignment(
        vehicleId: Long,
        vendorUserId: Long,
        startedAt: Instant,
    ) = error("not exercised by this test")

    override suspend fun startAssignment(
        vehicleId: Long,
        vendorUserId: Long,
        startedAt: Instant,
        locationSharingConsentedAt: Instant?,
    ) = error("not exercised by this test")

    override suspend fun startAssignment(
        vehicleId: Long,
        vendorUserId: Long,
        startedAt: Instant,
        locationSharingConsentedAt: Instant?,
        sessionFamilyId: String?,
        actorCapacity: DriverActorCapacity,
        isDriverContactSharingEnabled: Boolean,
    ) = error("not exercised by this test")

    override suspend fun endAssignment(
        id: Long,
        endedAt: Instant,
    ): Boolean {
        val index = assignments.indexOfFirst { it.id == id }
        if (index < 0 || !assignments[index].isActive) return false
        assignments[index] = assignments[index].copy(endedAt = endedAt)
        return true
    }
}

/** Records [markOffline] calls; every other method is unexercised by these tests and throws if
 * called, so an unexpected code path fails loudly instead of silently no-op'ing. */
internal class SpyVehicleLocationHub : VehicleLocationHub {
    val markedOffline = mutableListOf<Long>()

    override fun markOffline(vehicleId: Long) {
        markedOffline += vehicleId
    }

    override fun publish(update: VehicleLocationUpdate) = error("not exercised by this test")

    override fun lastKnownLocation(vehicleId: Long) = error("not exercised by this test")

    override fun subscribeNear(
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): Flow<VehicleLiveEvent> = emptyFlow()

    override fun snapshotNear(
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ) = error("not exercised by this test")
}

internal class CompanyServiceFixture(
    legalHoldChecker: LegalHoldChecker = NoOpLegalHoldChecker,
) {
    val companyRepository = FakeCompanyRepository()
    val membershipRepository =
        FakeCompanyMembershipRepository(companyRepository).also { memberships ->
            companyRepository.memberRoleLookup = { companyId, userId ->
                memberships.find(companyId, userId)?.role
            }
        }
    val companyFavoriteRepository = FakeCompanyFavoriteRepository()
    val vehicleRepository = FakeVehicleRepository()
    val assignmentRepository = FakeVehicleAssignmentRepository(vehicleRepository)
    val locationHub = SpyVehicleLocationHub()
    val syncService = FakeSyncService()
    val auditEntries = mutableListOf<SecurityAuditEntry>()
    val erasedIdempotencyUserIds = mutableListOf<Long>()
    val mediaDeletionOutboxRepository = FakeMediaDeletionOutboxRepository()
    val enqueuedPictureDeletionKeys: List<String>
        get() = mediaDeletionOutboxRepository.enqueuedKeys

    // The real VehicleAssignmentServiceI, not a hand-rolled fake — so
    // endActiveAssignmentForVendorInCompany's actual behavior (including the markOffline call
    // CompanyServiceI used to skip entirely) is genuinely exercised, not re-described.
    private val vehicleAssignmentService =
        VehicleAssignmentServiceI(
            vehicleAssignmentRepository = assignmentRepository,
            companyRepository = companyRepository,
            vehicleRepository = vehicleRepository,
            membershipRepository = membershipRepository,
            syncService = syncService,
            hub = locationHub,
            tx = NoopTransactionalRunner(),
            vehicleLocationRepository = NoOpVehicleLocationRepository,
            vehicleLocationHistoryOutboxRepository = NoOpVehicleLocationHistoryOutboxRepository,
        )

    val service =
        CompanyServiceI(
            companyRepository = companyRepository,
            membershipRepository = membershipRepository,
            companyFavoriteRepository = companyFavoriteRepository,
            vehicleRepository = vehicleRepository,
            vehicleAssignmentService = vehicleAssignmentService,
            syncService = syncService,
            tx = NoopTransactionalRunner(),
            mediaDeletionOutboxRepository = mediaDeletionOutboxRepository,
            auditLog =
                object : SecurityAuditLog {
                    override fun appendInCurrentTransaction(entry: SecurityAuditEntry) {
                        auditEntries.add(entry)
                    }
                },
            idempotencyEraser = { userId -> erasedIdempotencyUserIds += userId },
            legalHoldChecker = legalHoldChecker,
        )
}
