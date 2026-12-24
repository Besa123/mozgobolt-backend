/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.service

import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.JoinedAtIdKeysetCursor
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.company.domain.model.CompanyMembership
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicle.service.FakeVehicleCompanyRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import com.mozgobolt.feature.vehicleAssignment.link
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEvent
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class VehicleAssignmentServiceITest {
    /**
     * A spy that lets tests assert which vehicle the service told the hub to clear.
     * The notification count and vehicle ID are the behavior under test.
     */
    private class FakeVehicleLocationHub : VehicleLocationHub {
        val markedOffline = mutableListOf<Long>()

        override fun publish(update: VehicleLocationUpdate) = error("not exercised by this test")

        override fun markOffline(vehicleId: Long) {
            markedOffline += vehicleId
        }

        override fun lastKnownLocation(vehicleId: Long): VehicleLocationUpdate? = null

        override fun subscribeNear(
            latitude: Double,
            longitude: Double,
            radiusKm: Double,
        ): Flow<VehicleLiveEvent> = emptyFlow()

        override fun snapshotNear(
            latitude: Double,
            longitude: Double,
            radiusKm: Double,
        ): List<VehicleLocationUpdate> = emptyList()
    }

    private class FakeVehicleRepository : VehicleRepository {
        private val vehiclesById = mutableMapOf<Long, Vehicle>()
        var beforeNextLockedRead: ((Long) -> Unit)? = null

        fun seed(
            id: Long,
            companyId: Long,
        ): Vehicle {
            val vehicle =
                Vehicle(
                    id = id,
                    companyId = companyId,
                    label = "v$id",
                    licensePlate = "PLATE-$id",
                    pictureUrl = null,
                    createdAt = Instant.now(),
                )
            vehiclesById[id] = vehicle
            return vehicle
        }

        override suspend fun create(
            companyId: Long,
            label: String,
            licensePlate: String,
            pictureUrl: String?,
        ) = error("not exercised by this test")

        override suspend fun findById(vehicleId: Long): Vehicle? = vehiclesById[vehicleId]

        override suspend fun findByIdForUpdate(vehicleId: Long): Vehicle? {
            beforeNextLockedRead?.let { action ->
                beforeNextLockedRead = null
                action(vehicleId)
            }
            return findById(vehicleId)
        }

        fun remove(vehicleId: Long) {
            vehiclesById.remove(vehicleId)
        }

        fun moveToCompany(
            vehicleId: Long,
            companyId: Long,
        ) {
            val vehicle = checkNotNull(vehiclesById[vehicleId])
            vehiclesById[vehicleId] = vehicle.copy(companyId = companyId)
        }

        override suspend fun findAllByCompany(companyId: Long) = error("not exercised by this test")

        override suspend fun findPageByCompany(
            companyId: Long,
            limit: Int,
            cursor: IdKeysetCursor?,
        ) = error("not exercised by this test")

        override suspend fun findAllIdsByCompany(companyId: Long) =
            vehiclesById.values
                .filter { it.companyId == companyId }
                .map(Vehicle::id)
                .sorted()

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
            val updated = existing.copy(pictureUrl = pictureUrl, pictureStorageKey = pictureStorageKey)
            vehiclesById[vehicleId] = updated
            return updated
        }
    }

    private class FakeCompanyMembershipRepository : CompanyMembershipRepository {
        private val memberships = mutableListOf<CompanyMembership>()
        private val lookupCounts = mutableMapOf<Pair<Long, Long>, Int>()
        private var nextId = 1L
        var revokeAfterFirstLookup: Pair<Long, Long>? = null

        fun seed(
            companyId: Long,
            userId: Long,
            role: CompanyRole = CompanyRole.MEMBER,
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
        ): CompanyMembership? {
            val key = companyId to userId
            val lookupCount = lookupCounts.getOrDefault(key, 0) + 1
            lookupCounts[key] = lookupCount
            if (key == revokeAfterFirstLookup && lookupCount > 1) return null

            return memberships.find { it.companyId == companyId && it.userId == userId }
        }

        override suspend fun findAllForCompany(companyId: Long) = error("not exercised by this test")

        override suspend fun findPageForCompany(
            companyId: Long,
            limit: Int,
            cursor: JoinedAtIdKeysetCursor?,
        ) = error("not exercised by this test")

        override suspend fun findUserIdsForCompany(companyId: Long): List<Long> =
            memberships.filter { it.companyId == companyId }.map(CompanyMembership::userId)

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

    /** In-memory but faithful to the real repository's contract: `startAssignment` can be forced
     * to report "lost the race" (see [rejectNextStart]) the same way the real one does when
     * `insertIgnore` inserts zero rows — this is what lets [VehicleAssignmentServiceITest]
     * exercise that path without a real database. [loseNextStartToConcurrentWinner] goes further:
     * it simulates a *genuinely* concurrent request from another vendor actually winning the
     * insert between this call's own read and its insert attempt — something an upfront
     * `findActiveForVehicle` read (before any insert) can never observe by construction. */
    private class FakeVehicleAssignmentRepository : VehicleAssignmentRepository {
        private val assignments = mutableListOf<VehicleAssignment>()
        private var nextId = 1L
        var rejectNextStart = false
        var rejectNextEnd = false
        private var phantomWinnerVendorUserId: Long? = null

        fun loseNextStartToConcurrentWinner(vendorUserId: Long) {
            phantomWinnerVendorUserId = vendorUserId
        }

        override suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment? =
            assignments.find { it.vendorUserId == vendorUserId && it.isActive }

        override suspend fun findActiveDetailsForVendor(vendorUserId: Long): ActiveVehicleAssignment? =
            error("not exercised by this test")

        override suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment? =
            assignments.find { it.vehicleId == vehicleId && it.isActive }

        override suspend fun findAllForCompany(companyId: Long): List<VehicleAssignment> = assignments.toList()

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
        ): VehicleAssignment? {
            phantomWinnerVendorUserId?.let { winnerId ->
                phantomWinnerVendorUserId = null
                assignments +=
                    VehicleAssignment(
                        id = nextId++,
                        vehicleId = vehicleId,
                        vendorUserId = winnerId,
                        startedAt = startedAt,
                    )
                return null
            }
            if (rejectNextStart) {
                rejectNextStart = false
                return null
            }
            val assignment =
                VehicleAssignment(
                    id = nextId++,
                    vehicleId = vehicleId,
                    vendorUserId = vendorUserId,
                    startedAt = startedAt,
                )
            assignments += assignment
            return assignment
        }

        override suspend fun startAssignment(
            vehicleId: Long,
            vendorUserId: Long,
            startedAt: Instant,
            locationSharingConsentedAt: Instant?,
        ): VehicleAssignment? =
            startAssignment(
                vehicleId = vehicleId,
                vendorUserId = vendorUserId,
                startedAt = startedAt,
                locationSharingConsentedAt = locationSharingConsentedAt,
                sessionFamilyId = null,
            )

        override suspend fun startAssignment(
            vehicleId: Long,
            vendorUserId: Long,
            startedAt: Instant,
            locationSharingConsentedAt: Instant?,
            sessionFamilyId: String?,
        ): VehicleAssignment? {
            phantomWinnerVendorUserId?.let { winnerId ->
                phantomWinnerVendorUserId = null
                assignments +=
                    VehicleAssignment(
                        id = nextId++,
                        vehicleId = vehicleId,
                        vendorUserId = winnerId,
                        startedAt = startedAt,
                        locationSharingConsentedAt = locationSharingConsentedAt,
                        sessionFamilyId = sessionFamilyId,
                    )
                return null
            }
            val assignment =
                startAssignment(
                    vehicleId = vehicleId,
                    vendorUserId = vendorUserId,
                    startedAt = startedAt,
                ) ?: return null
            val withConsent =
                assignment.copy(
                    locationSharingConsentedAt = locationSharingConsentedAt,
                    sessionFamilyId = sessionFamilyId,
                )
            val index = assignments.indexOfFirst { it.id == assignment.id }
            assignments[index] = withConsent
            return withConsent
        }

        override suspend fun endAssignment(
            id: Long,
            endedAt: Instant,
        ): Boolean {
            if (rejectNextEnd) {
                rejectNextEnd = false
                return false
            }
            val index = assignments.indexOfFirst { it.id == id }
            if (index < 0 || !assignments[index].isActive) return false
            assignments[index] = assignments[index].copy(endedAt = endedAt)
            return true
        }

        override suspend fun recordTelemetryReceived(
            assignmentId: Long,
            vendorUserId: Long,
            sessionFamilyId: String,
            receivedAt: Instant,
        ): Boolean =
            assignments.any {
                it.id == assignmentId &&
                    it.vendorUserId == vendorUserId &&
                    it.sessionFamilyId == sessionFamilyId &&
                    it.isActive
            }
    }

    private class FakeAssignmentCompanyRepository(
        private val delegate: CompanyRepository = FakeVehicleCompanyRepository(),
    ) : CompanyRepository by delegate {
        var missingCompanyOnLock: Long? = null

        override suspend fun findByIdForUpdate(companyId: Long) =
            if (companyId == missingCompanyOnLock) {
                null
            } else {
                delegate.findByIdForUpdate(companyId)
            }
    }

    private class Fixture {
        val vehicleRepository = FakeVehicleRepository()
        val membershipRepository = FakeCompanyMembershipRepository()
        val companyRepository = FakeAssignmentCompanyRepository()
        val assignmentRepository = FakeVehicleAssignmentRepository()
        val syncService = FakeSyncService()
        val hub = FakeVehicleLocationHub()
        val service =
            VehicleAssignmentServiceI(
                vehicleAssignmentRepository = assignmentRepository,
                companyRepository = companyRepository,
                vehicleRepository = vehicleRepository,
                membershipRepository = membershipRepository,
                syncService = syncService,
                hub = hub,
                tx = NoopTransactionalRunner(),
            )
        private var nextUserId = 1000L

        fun seedVendor(companyId: Long?): Long {
            val userId = nextUserId++
            if (companyId != null) membershipRepository.seed(companyId, userId)
            return userId
        }
    }

    // --- link() ---

    @Test
    fun `linking to an unassigned vehicle in the vendor's own company succeeds`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)

            val result = fx.service.link(vendorUserId = vendorId, vehicleId = 10)

            val assignment = result.fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            assertEquals(10L, assignment.vehicleId)
            assertTrue(assignment.isActive)
            assertTrue(fx.syncService.recorded.any { it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT })
        }
    }

    @Test
    fun `linking with customer sharing requested persists the consent time`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)

            val result = fx.service.link(vendorId, 10, shareLocationWithCustomers = true)

            val assignment = result.fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            assertNotNull(assignment.locationSharingConsentedAt)
            assertTrue(assignment.sharesLocationWithCustomers)
        }
    }

    @Test
    fun `linking to a vehicle that doesn't exist is rejected`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)

            val result = fx.service.link(vendorUserId = vendorId, vehicleId = 999)

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(VehicleAssignmentError.VEHICLE_NOT_FOUND, it)
            })
        }
    }

    @Test
    fun `linking to an archived vehicle is rejected`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.vehicleRepository.archive(10)

            val result = fx.service.link(vendorUserId = vendorId, vehicleId = 10)

            result.fold(onSuccess = { fail("expected VEHICLE_ARCHIVED but got success") }, onError = {
                assertEquals(VehicleAssignmentError.VEHICLE_ARCHIVED, it)
            })
        }
    }

    @Test
    fun `linking to another company's vehicle returns VEHICLE_NOT_FOUND to avoid cross-tenant ID oracle`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 2)

            val result = fx.service.link(vendorUserId = vendorId, vehicleId = 10)

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(VehicleAssignmentError.VEHICLE_NOT_FOUND, it)
            })
        }
    }

    @Test
    fun `linking is rejected if the company disappears after the initial vehicle read`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.companyRepository.missingCompanyOnLock = 1

            val result = fx.service.link(vendorId, 10)

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(VehicleAssignmentError.VEHICLE_NOT_FOUND, it)
            })
            assertNull(fx.assignmentRepository.findActiveForVendor(vendorId))
        }
    }

    @Test
    fun `linking is rejected if vehicle ownership changes before the locked reread`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.vehicleRepository.beforeNextLockedRead = { vehicleId ->
                fx.vehicleRepository.moveToCompany(vehicleId, companyId = 2)
            }

            val result = fx.service.link(vendorId, 10)

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(VehicleAssignmentError.VEHICLE_NOT_FOUND, it)
            })
            assertNull(fx.assignmentRepository.findActiveForVendor(vendorId))
        }
    }

    @Test
    fun `linking is rejected if membership is revoked before the locked authorization recheck`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.membershipRepository.revokeAfterFirstLookup = 1L to vendorId

            val result = fx.service.link(vendorId, 10)

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(VehicleAssignmentError.VEHICLE_NOT_FOUND, it)
            })
            assertNull(fx.assignmentRepository.findActiveForVendor(vendorId))
        }
    }

    @Test
    fun `a vendor with no company membership at all cannot link to any vehicle`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = null)
            fx.vehicleRepository.seed(id = 10, companyId = 1)

            val result = fx.service.link(vendorUserId = vendorId, vehicleId = 10)

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(VehicleAssignmentError.VEHICLE_NOT_FOUND, it)
            })
        }
    }

    @Test
    fun `a plain member, not just an admin, can link to their company's vehicle`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = null)
            fx.membershipRepository.seed(companyId = 1, userId = vendorId, role = CompanyRole.MEMBER)
            fx.vehicleRepository.seed(id = 10, companyId = 1)

            val result = fx.service.link(vendorUserId = vendorId, vehicleId = 10)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
        }
    }

    @Test
    fun `linking to a vehicle already actively assigned to a different vendor is rejected`() {
        runBlocking {
            val fx = Fixture()
            val firstVendor = fx.seedVendor(companyId = 1)
            val secondVendor = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.service.link(firstVendor, 10).fold(onSuccess = {}, onError = { fail("$it") })

            val result = fx.service.link(vendorUserId = secondVendor, vehicleId = 10)

            result.fold(onSuccess = { fail("expected VEHICLE_ALREADY_ASSIGNED but got success") }, onError = {
                assertEquals(VehicleAssignmentError.VEHICLE_ALREADY_ASSIGNED, it)
            })
        }
    }

    @Test
    fun `linking to a vehicle the vendor is already linked to is a no-op that returns the existing assignment`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            val first =
                fx.service
                    .link(
                        vendorUserId = vendorId,
                        vehicleId = 10,
                        shareLocationWithCustomers = true,
                        expectedCurrentAssignmentId = null,
                    ).fold(onSuccess = { it }, onError = { fail("$it") })

            val result =
                fx.service.link(
                    vendorUserId = vendorId,
                    vehicleId = 10,
                    shareLocationWithCustomers = false,
                    expectedCurrentAssignmentId = null,
                )

            val second = result.fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            assertEquals(first.id, second.id, "relinking to the same vehicle must not create a second assignment row")
            assertTrue(second.sharesLocationWithCustomers, "a same-target retry must preserve its original consent")
        }
    }

    @Test
    fun `a stale expected assignment cannot replace a newer active shift`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.vehicleRepository.seed(id = 20, companyId = 1)
            fx.vehicleRepository.seed(id = 30, companyId = 1)
            val original =
                fx.service.link(vendorId, 10).fold(onSuccess = { it }, onError = { fail("setup failed: $it") })
            val current =
                fx.service
                    .link(
                        vendorUserId = vendorId,
                        vehicleId = 20,
                        shareLocationWithCustomers = false,
                        expectedCurrentAssignmentId = original.id,
                    ).fold(onSuccess = { it }, onError = { fail("switch failed: $it") })
            val recordedCount = fx.syncService.recorded.size
            val offlineVehicles = fx.hub.markedOffline.toList()

            val result =
                fx.service.link(
                    vendorUserId = vendorId,
                    vehicleId = 30,
                    shareLocationWithCustomers = true,
                    expectedCurrentAssignmentId = original.id,
                )

            result.fold(
                onSuccess = { fail("expected STALE_ASSIGNMENT but got success") },
                onError = { assertEquals(VehicleAssignmentError.STALE_ASSIGNMENT, it) },
            )
            assertEquals(current.id, fx.service.findActiveForVendor(vendorId)?.id)
            assertNull(fx.assignmentRepository.findActiveForVehicle(30))
            assertEquals(recordedCount, fx.syncService.recorded.size)
            assertEquals(offlineVehicles, fx.hub.markedOffline)
        }
    }

    @Test
    fun `a failed conditional end rejects the replacement without starting a new shift`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.vehicleRepository.seed(id = 20, companyId = 1)
            val current =
                fx.service.link(vendorId, 10).fold(onSuccess = { it }, onError = { fail("setup failed: $it") })
            val recordedCount = fx.syncService.recorded.size
            fx.assignmentRepository.rejectNextEnd = true

            val result =
                fx.service.link(
                    vendorUserId = vendorId,
                    vehicleId = 20,
                    shareLocationWithCustomers = false,
                    expectedCurrentAssignmentId = current.id,
                )

            result.fold(
                onSuccess = { fail("expected STALE_ASSIGNMENT but got success") },
                onError = { assertEquals(VehicleAssignmentError.STALE_ASSIGNMENT, it) },
            )
            assertEquals(current.id, fx.service.findActiveForVendor(vendorId)?.id)
            assertNull(fx.assignmentRepository.findActiveForVehicle(20))
            assertEquals(recordedCount, fx.syncService.recorded.size)
            assertTrue(fx.hub.markedOffline.isEmpty())
        }
    }

    @Test
    fun `linking to a new vehicle ends the vendor's previous active assignment`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.vehicleRepository.seed(id = 20, companyId = 1)
            val first = fx.service.link(vendorId, 10).fold(onSuccess = { it }, onError = { fail("$it") })

            val second =
                fx.service
                    .link(
                        vendorUserId = vendorId,
                        vehicleId = 20,
                        shareLocationWithCustomers = false,
                        expectedCurrentAssignmentId = first.id,
                    ).fold(onSuccess = { it }, onError = { fail("$it") })

            assertEquals(20L, second.vehicleId)
            val stillActiveForVehicleTen = fx.assignmentRepository.findActiveForVehicle(10)
            assertNull(stillActiveForVehicleTen, "the old assignment must have been ended, not left dangling active")
            assertEquals(20L, fx.service.findActiveForVendor(vendorId)?.vehicleId)
            assertEquals(
                2,
                fx.syncService.recorded.count {
                    it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT && it.entityId == first.id
                },
                "sync must include the old assignment's transition to ended",
            )
            assertEquals(
                1,
                fx.syncService.recorded.count {
                    it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT && it.entityId == second.id
                },
                "sync must include the new active assignment",
            )
            assertEquals(listOf(10L), fx.hub.markedOffline, "the previous vehicle must leave the live map")
        }
    }

    @Test
    fun `switching vehicles notifies only members of the old and new companies`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = null)
            val oldCompanyMemberId = fx.seedVendor(companyId = 1)
            val newCompanyMemberId = fx.seedVendor(companyId = 2)
            fx.seedVendor(companyId = 3)
            fx.membershipRepository.seed(companyId = 1, userId = vendorId)
            fx.membershipRepository.seed(companyId = 2, userId = vendorId)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.vehicleRepository.seed(id = 20, companyId = 2)
            val previous =
                fx.service.link(vendorId, 10).fold(onSuccess = { it }, onError = { fail("setup failed: $it") })
            fx.syncService.recorded.clear()

            val replacement =
                fx.service
                    .link(
                        vendorUserId = vendorId,
                        vehicleId = 20,
                        shareLocationWithCustomers = false,
                        expectedCurrentAssignmentId = previous.id,
                    ).fold(onSuccess = { it }, onError = { fail("switch failed: $it") })

            val oldAssignmentChanges =
                fx.syncService.recorded.filter {
                    it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT && it.entityId == previous.id
                }
            val newAssignmentChanges =
                fx.syncService.recorded.filter {
                    it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT && it.entityId == replacement.id
                }
            assertEquals(setOf(vendorId, oldCompanyMemberId), oldAssignmentChanges.map { it.userId }.toSet())
            assertEquals(setOf(vendorId, newCompanyMemberId), newAssignmentChanges.map { it.userId }.toSet())
        }
    }

    @Test
    fun `REGRESSION losing the DB-level race is reported as VEHICLE_ALREADY_ASSIGNED, not thrown`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.assignmentRepository.rejectNextStart = true

            val result = fx.service.link(vendorUserId = vendorId, vehicleId = 10)

            result.fold(onSuccess = { fail("expected VEHICLE_ALREADY_ASSIGNED but got success") }, onError = {
                assertEquals(VehicleAssignmentError.VEHICLE_ALREADY_ASSIGNED, it)
            })
            assertTrue(
                fx.syncService.recorded.isEmpty(),
                "no sync event for an assignment that was never actually created",
            )
        }
    }

    @Test
    fun `REGRESSION losing the race to a concurrent request from the SAME vendor is still a success`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.assignmentRepository.loseNextStartToConcurrentWinner(vendorId)

            val result = fx.service.link(vendorUserId = vendorId, vehicleId = 10)

            val assignment = result.fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            assertEquals(vendorId, assignment.vendorUserId)
            assertTrue(
                fx.syncService.recorded.isEmpty(),
                "this call created nothing itself — the concurrent winner already recorded its own sync event",
            )
        }
    }

    @Test
    fun `same-vendor race while switching vehicles still ends and syncs the previous assignment`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.vehicleRepository.seed(id = 20, companyId = 1)
            val previous =
                fx.service.link(vendorId, 10).fold(onSuccess = { it }, onError = { fail("setup failed: $it") })
            fx.assignmentRepository.loseNextStartToConcurrentWinner(vendorId)

            val result =
                fx.service.link(
                    vendorUserId = vendorId,
                    vehicleId = 20,
                    shareLocationWithCustomers = false,
                    expectedCurrentAssignmentId = previous.id,
                )

            val winner = result.fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            assertEquals(20L, winner.vehicleId)
            assertNull(fx.assignmentRepository.findActiveForVehicle(10))
            assertEquals(2, fx.syncService.recorded.count { it.entityId == previous.id })
            assertEquals(listOf(10L), fx.hub.markedOffline)
        }
    }

    @Test
    fun `losing the race to a concurrent request from a DIFFERENT vendor is correctly rejected`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            val otherVendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.assignmentRepository.loseNextStartToConcurrentWinner(otherVendorId)

            val result = fx.service.link(vendorUserId = vendorId, vehicleId = 10)

            result.fold(onSuccess = { fail("expected VEHICLE_ALREADY_ASSIGNED but got success") }, onError = {
                assertEquals(VehicleAssignmentError.VEHICLE_ALREADY_ASSIGNED, it)
            })
            assertTrue(
                fx.hub.markedOffline.isEmpty(),
                "the failed switch must not clear the previous vehicle from the live map",
            )
        }
    }

    @Test
    fun `REGRESSION losing the race for a different vehicle still fails cleanly with a prior session active`() {
        // This only proves link() converts the internal rollback signal (LostAssignmentRaceException)
        // back into a normal AppResult.Error rather than letting it escape uncaught, even when a
        // prior active assignment existed and had to be ended first. It does NOT prove that prior
        // assignment's end is actually rolled back — NoopTransactionalRunner has no real
        // transactional semantics to roll back. See VehicleAssignmentServiceRealDatabaseTest's
        // "never loses your own current session" test for the one that proves the actual rollback
        // against a real Postgres transaction.
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            val otherVendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.vehicleRepository.seed(id = 20, companyId = 1)
            val previous =
                fx.service.link(vendorId, 10).fold(onSuccess = { it }, onError = { fail("setup failed: $it") })

            fx.assignmentRepository.loseNextStartToConcurrentWinner(otherVendorId)
            val result =
                fx.service.link(
                    vendorUserId = vendorId,
                    vehicleId = 20,
                    shareLocationWithCustomers = false,
                    expectedCurrentAssignmentId = previous.id,
                )

            result.fold(onSuccess = { fail("expected VEHICLE_ALREADY_ASSIGNED but got success") }, onError = {
                assertEquals(VehicleAssignmentError.VEHICLE_ALREADY_ASSIGNED, it)
            })
            assertTrue(
                fx.hub.markedOffline.isEmpty(),
                "a rolled-back failed vehicle switch must not clear the previous vehicle from the live map",
            )
        }
    }

    // --- unlink() ---

    @Test
    fun `unlinking an active assignment succeeds`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            val assignment =
                fx.service.link(vendorId, 10).fold(onSuccess = { it }, onError = { fail("$it") })

            val result = fx.service.unlink(vendorUserId = vendorId, vehicleId = 10)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertNull(fx.service.findActiveForVendor(vendorId))
            assertEquals(listOf(10L), fx.hub.markedOffline, "hub must learn vehicle 10 went offline")
            val event = fx.syncService.recorded.last()
            assertEquals(vendorId, event.userId)
            assertEquals(SyncEntityType.VEHICLE_ASSIGNMENT, event.entityType)
            assertEquals(assignment.id, event.entityId)
            assertEquals(SyncOperation.UPSERT, event.operation)
        }
    }

    @Test
    fun `unlinking with no active assignment at all is rejected`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)

            val result = fx.service.unlink(vendorUserId = vendorId, vehicleId = 10)

            result.fold(onSuccess = { fail("expected NOT_LINKED but got success") }, onError = {
                assertEquals(VehicleAssignmentError.NOT_LINKED, it)
            })
            assertTrue(fx.hub.markedOffline.isEmpty(), "nothing to signal — no assignment was actually ended")
        }
    }

    @Test
    fun `unlinking the wrong vehicle while actively linked to a different one is rejected`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.vehicleRepository.seed(id = 20, companyId = 1)
            fx.service.link(vendorId, 10).fold(onSuccess = {}, onError = { fail("$it") })

            val result = fx.service.unlink(vendorUserId = vendorId, vehicleId = 20)

            result.fold(onSuccess = { fail("expected NOT_LINKED but got success") }, onError = {
                assertEquals(VehicleAssignmentError.NOT_LINKED, it)
            })
            // The real (correct) assignment to vehicle 10 must be untouched by the wrong-vehicle
            // unlink attempt.
            assertEquals(10L, fx.service.findActiveForVendor(vendorId)?.vehicleId)
            assertTrue(fx.hub.markedOffline.isEmpty(), "nothing to signal — no assignment was actually ended")
        }
    }

    // --- endActiveAssignment() ---

    @Test
    fun `an admin can force-end another vendor's active session on the company's vehicle`() {
        runBlocking {
            val fx = Fixture()
            val adminId = fx.seedVendor(companyId = 1, role = CompanyRole.ADMIN)
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.service.link(vendorId, 10).fold(onSuccess = {}, onError = { fail("$it") })
            val assignment = fx.assignmentRepository.findActiveForVehicle(10)!!
            val syncCountBeforeEnd = fx.syncService.recorded.size

            val result = fx.service.endActiveAssignment(adminUserId = adminId, vehicleId = 10)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertNull(fx.service.findActiveForVendor(vendorId))
            assertEquals(listOf(10L), fx.hub.markedOffline, "hub must learn vehicle 10 went offline")
            val endChanges = fx.syncService.recorded.drop(syncCountBeforeEnd)
            assertEquals(setOf(adminId, vendorId), endChanges.map { it.userId }.toSet())
            assertTrue(endChanges.all { it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT })
            assertTrue(endChanges.all { it.entityId == assignment.id })
            assertTrue(endChanges.all { it.operation == SyncOperation.UPSERT })
        }
    }

    @Test
    fun `a plain member cannot force-end anyone's active session`() {
        runBlocking {
            val fx = Fixture()
            val otherMemberId = fx.seedVendor(companyId = 1)
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.service.link(vendorId, 10).fold(onSuccess = {}, onError = { fail("$it") })

            val result = fx.service.endActiveAssignment(adminUserId = otherMemberId, vehicleId = 10)

            result.fold(onSuccess = { fail("expected NOT_ADMIN but got success") }, onError = {
                assertEquals(VehicleAssignmentError.NOT_ADMIN, it)
            })
            assertEquals(10L, fx.service.findActiveForVendor(vendorId)?.vehicleId)
            assertTrue(fx.hub.markedOffline.isEmpty(), "nothing to signal — no assignment was actually ended")
        }
    }

    @Test
    fun `force-ending a vehicle with no active assignment is rejected`() {
        runBlocking {
            val fx = Fixture()
            val adminId = fx.seedVendor(companyId = 1, role = CompanyRole.ADMIN)
            fx.vehicleRepository.seed(id = 10, companyId = 1)

            val result = fx.service.endActiveAssignment(adminUserId = adminId, vehicleId = 10)

            result.fold(onSuccess = { fail("expected NO_ACTIVE_ASSIGNMENT but got success") }, onError = {
                assertEquals(VehicleAssignmentError.NO_ACTIVE_ASSIGNMENT, it)
            })
            assertTrue(fx.hub.markedOffline.isEmpty(), "nothing to signal — no assignment was actually ended")
        }
    }

    @Test
    fun `force-ending an unknown vehicle is rejected`() {
        runBlocking {
            val fx = Fixture()
            val adminId = fx.seedVendor(companyId = 1, role = CompanyRole.ADMIN)

            val result = fx.service.endActiveAssignment(adminUserId = adminId, vehicleId = 999)

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(VehicleAssignmentError.VEHICLE_NOT_FOUND, it)
            })
            assertTrue(fx.hub.markedOffline.isEmpty(), "nothing to signal — no assignment was actually ended")
        }
    }

    @Test
    fun `force-ending by an admin of a DIFFERENT company is rejected`() {
        runBlocking {
            val fx = Fixture()
            val otherCompanyAdminId = fx.seedVendor(companyId = 2, role = CompanyRole.ADMIN)
            val vendorId = fx.seedVendor(companyId = 1)
            fx.vehicleRepository.seed(id = 10, companyId = 1)
            fx.service.link(vendorId, 10).fold(onSuccess = {}, onError = { fail("$it") })

            val result = fx.service.endActiveAssignment(adminUserId = otherCompanyAdminId, vehicleId = 10)

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(VehicleAssignmentError.VEHICLE_NOT_FOUND, it)
            })
            assertTrue(fx.hub.markedOffline.isEmpty(), "nothing to signal — no assignment was actually ended")
        }
    }

    // --- findActiveForVendor() ---

    @Test
    fun `findActiveForVendor is null for a vendor who has never linked to anything`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)

            assertNull(fx.service.findActiveForVendor(vendorId))
        }
    }

    private fun Fixture.seedVendor(
        companyId: Long,
        role: CompanyRole,
    ): Long {
        val vendorId = seedVendor(companyId = null)
        membershipRepository.seed(companyId, vendorId, role)
        return vendorId
    }

    // --- endActiveAssignmentForVendorInCompany() ---
    // Internal callers own the corresponding sync event and post-commit live-map notification so
    // they can batch both with other effects in the transaction that owns the mutation.

    @Test
    fun `ends the vendor's active assignment when it belongs to the given company`() {
        runBlocking {
            val fx = Fixture()
            val companyId = 1L
            val vehicleId = fx.vehicleRepository.seed(id = 1, companyId = companyId).id
            val vendorId = fx.seedVendor(companyId)
            fx.service.link(vendorId, vehicleId).fold(onSuccess = {}, onError = { fail("$it") })

            val endedAssignment = fx.service.endActiveAssignmentForVendorInCompany(vendorId, companyId)

            assertEquals(vehicleId, endedAssignment?.vehicleId)
            assertEquals(vendorId, endedAssignment?.vendorUserId)
            val ended = assertNotNull(endedAssignment)
            assertNotNull(ended.endedAt)
            assertFalse(ended.isActive)
            assertNull(fx.service.findActiveForVendor(vendorId))
            assertTrue(
                fx.hub.markedOffline.isEmpty(),
                "the internal end primitive must leave live notification to its post-commit caller",
            )
            fx.service.notifyEndedAssignments(listOf(ended, ended))
            assertEquals(listOf(vehicleId), fx.hub.markedOffline)
            assertEquals(
                1,
                fx.syncService.recorded.count { it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT },
                "only link() should record an event; the caller batches the end event",
            )
        }
    }

    @Test
    fun `does nothing when the vendor's active assignment belongs to a different company`() {
        runBlocking {
            val fx = Fixture()
            val actualCompanyId = 1L
            val vehicleId = fx.vehicleRepository.seed(id = 1, companyId = actualCompanyId).id
            val vendorId = fx.seedVendor(actualCompanyId)
            fx.service.link(vendorId, vehicleId).fold(onSuccess = {}, onError = { fail("$it") })

            fx.service.endActiveAssignmentForVendorInCompany(vendorId, companyId = 999)

            assertEquals(vehicleId, fx.service.findActiveForVendor(vendorId)?.vehicleId)
            assertTrue(fx.hub.markedOffline.isEmpty())
        }
    }

    @Test
    fun `does nothing when the vendor has no active assignment at all`() {
        runBlocking {
            val fx = Fixture()
            val vendorId = fx.seedVendor(companyId = 1)

            fx.service.endActiveAssignmentForVendorInCompany(vendorId, companyId = 1)

            assertTrue(fx.hub.markedOffline.isEmpty())
        }
    }

    // --- endAllActiveAssignmentsForCompany() ---

    @Test
    fun `ends all active company assignments in vehicle order without emitting side effects`() {
        runBlocking {
            val fx = Fixture()
            val vehicleTwenty = fx.vehicleRepository.seed(id = 20, companyId = 1)
            val vehicleTen = fx.vehicleRepository.seed(id = 10, companyId = 1)
            val firstVendor = fx.seedVendor(companyId = 1)
            val secondVendor = fx.seedVendor(companyId = 1)
            fx.service.link(firstVendor, vehicleTwenty.id).fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.link(secondVendor, vehicleTen.id).fold(onSuccess = {}, onError = { fail("$it") })
            val syncCountBeforeEnd = fx.syncService.recorded.size

            val ended = fx.service.endAllActiveAssignmentsForCompany(companyId = 1)

            assertEquals(listOf(10L, 20L), ended.map(VehicleAssignment::vehicleId))
            assertTrue(ended.all { it.endedAt != null })
            assertNull(fx.assignmentRepository.findActiveForVehicle(vehicleTen.id))
            assertNull(fx.assignmentRepository.findActiveForVehicle(vehicleTwenty.id))
            assertEquals(syncCountBeforeEnd, fx.syncService.recorded.size)
            assertTrue(fx.hub.markedOffline.isEmpty())
        }
    }

    @Test
    fun `endAllActiveAssignmentsForCompany returns empty when the company is missing`() {
        runBlocking {
            val fx = Fixture()
            val vehicle = fx.vehicleRepository.seed(id = 10, companyId = 1)
            val vendorId = fx.seedVendor(companyId = 1)
            fx.service.link(vendorId, vehicle.id).fold(onSuccess = {}, onError = { fail("$it") })
            fx.companyRepository.missingCompanyOnLock = 1

            val ended = fx.service.endAllActiveAssignmentsForCompany(companyId = 1)

            assertTrue(ended.isEmpty())
            assertEquals(vehicle.id, fx.assignmentRepository.findActiveForVendor(vendorId)?.vehicleId)
        }
    }

    @Test
    fun `endActiveAssignmentForVendor ends and syncs the current assignment without notifying the hub`() {
        runBlocking {
            val fx = Fixture()
            val vehicle = fx.vehicleRepository.seed(id = 10, companyId = 1)
            val vendorId = fx.seedVendor(companyId = 1)
            val assignment =
                fx.service.link(vendorId, vehicle.id).fold(onSuccess = { it }, onError = { fail("$it") })
            val syncCountBeforeEnd = fx.syncService.recorded.size

            val ended = fx.service.endActiveAssignmentForVendor(vendorId)

            assertEquals(assignment.id, ended?.id)
            assertNotNull(ended?.endedAt)
            assertNull(fx.assignmentRepository.findActiveForVendor(vendorId))
            assertEquals(syncCountBeforeEnd + 1, fx.syncService.recorded.size)
            assertTrue(fx.hub.markedOffline.isEmpty())
        }
    }

    @Test
    fun `endActiveAssignmentForVendor returns null when another operation already ended the row`() {
        runBlocking {
            val fx = Fixture()
            val vehicle = fx.vehicleRepository.seed(id = 10, companyId = 1)
            val vendorId = fx.seedVendor(companyId = 1)
            fx.service.link(vendorId, vehicle.id).fold(onSuccess = {}, onError = { fail("$it") })
            val syncCountBeforeEnd = fx.syncService.recorded.size
            fx.assignmentRepository.rejectNextEnd = true

            val ended = fx.service.endActiveAssignmentForVendor(vendorId)

            assertNull(ended)
            assertEquals(vehicle.id, fx.assignmentRepository.findActiveForVendor(vendorId)?.vehicleId)
            assertEquals(syncCountBeforeEnd, fx.syncService.recorded.size)
        }
    }
}
