/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.service

import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.vehicle.service.FakeCompanyMembershipRepository
import com.mozgobolt.feature.vehicle.service.FakeVehicleRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentPauseInterval
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEvent
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

class VehicleAssignmentStaleSessionReaperTest {
    @Test
    fun `nonpositive or infinite reaper windows are rejected`() =
        runBlocking<Unit> {
            val backgroundScope = ApplicationBackgroundScope()
            val repository = FakeVehicleAssignmentRepository(emptyList())
            val vehicleRepository = FakeVehicleRepository()
            val membershipRepository = FakeCompanyMembershipRepository()
            val syncService = FakeSyncService()
            val hub = RecordingVehicleLocationHub()

            fun reaper(
                checkInterval: Duration = 1.hours,
                inactivityWindow: Duration = 12.hours,
            ) = VehicleAssignmentStaleSessionReaper(
                vehicleAssignmentRepository = repository,
                vehicleRepository = vehicleRepository,
                membershipRepository = membershipRepository,
                syncService = syncService,
                hub = hub,
                tx = InlineTransactionalRunner,
                backgroundScope = backgroundScope,
                checkInterval = checkInterval,
                inactivityWindow = inactivityWindow,
            )

            try {
                assertFailsWith<IllegalArgumentException> { reaper(checkInterval = Duration.ZERO) }
                assertFailsWith<IllegalArgumentException> { reaper(checkInterval = Duration.INFINITE) }
                assertFailsWith<IllegalArgumentException> { reaper(inactivityWindow = Duration.ZERO) }
                assertFailsWith<IllegalArgumentException> { reaper(inactivityWindow = Duration.INFINITE) }
            } finally {
                backgroundScope.cancel()
            }
        }

    @Test
    fun `stale cutoff uses the repository database clock`() {
        runBlocking {
            val databaseTime = Instant.parse("2026-01-01T12:00:00Z")
            val repository = FakeVehicleAssignmentRepository(emptyList(), databaseTime = databaseTime)
            val vehicleRepository = FakeVehicleRepository()
            val membershipRepository = FakeCompanyMembershipRepository()
            val backgroundScope = ApplicationBackgroundScope()
            val reaper =
                VehicleAssignmentStaleSessionReaper(
                    vehicleAssignmentRepository = repository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = RecordingVehicleLocationHub(),
                    tx = InlineTransactionalRunner,
                    backgroundScope = backgroundScope,
                    inactivityWindow = 1.nanoseconds,
                )

            try {
                assertEquals(0, reaper.expireStaleAssignments())
                assertEquals(databaseTime.minusNanos(1), repository.lastRequestedCutoff)
            } finally {
                backgroundScope.cancel()
            }
        }
    }

    @Test
    fun `successful stale assignment cleanup records sync and clears its live location`() {
        runBlocking {
            val vehicleRepository = FakeVehicleRepository()
            val vehicle =
                checkNotNull(
                    vehicleRepository.create(
                        companyId = 1,
                        label = "Test vehicle",
                        licensePlate = "STALE-1",
                    ),
                )
            val membershipRepository = FakeCompanyMembershipRepository()
            membershipRepository.seed(companyId = 1, userId = 8, role = CompanyRole.MEMBER)
            membershipRepository.seed(companyId = 1, userId = 9, role = CompanyRole.ADMIN)
            membershipRepository.seed(companyId = 1, userId = 11, role = CompanyRole.MEMBER)
            membershipRepository.seed(companyId = 2, userId = 10, role = CompanyRole.ADMIN)
            val assignment =
                VehicleAssignment(
                    id = 4,
                    vehicleId = vehicle.id,
                    vendorUserId = 8,
                    startedAt = Instant.EPOCH,
                )
            val repository = FakeVehicleAssignmentRepository(listOf(assignment))
            val syncService = FakeSyncService()
            val hub = RecordingVehicleLocationHub()
            val backgroundScope = ApplicationBackgroundScope()
            val reaper =
                VehicleAssignmentStaleSessionReaper(
                    vehicleAssignmentRepository = repository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = syncService,
                    hub = hub,
                    tx = InlineTransactionalRunner,
                    backgroundScope = backgroundScope,
                    inactivityWindow = 1.milliseconds,
                )

            try {
                val endedCount = reaper.expireStaleAssignments()

                assertEquals(1, endedCount)
                assertEquals(listOf(assignment.id), repository.endedAssignmentIds)
                assertEquals(100, repository.lastRequestedLimit)
                assertEquals(listOf(8L, 9L), syncService.recorded.map { it.userId })
                assertTrue(syncService.recorded.all { it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT })
                assertTrue(syncService.recorded.all { it.operation == SyncOperation.UPSERT })
                assertTrue(syncService.recorded.all { it.entityId == assignment.id })
                assertEquals(listOf(vehicle.id to assignment.id), hub.endedAssignments)
            } finally {
                backgroundScope.cancel()
            }
        }
    }

    @Test
    fun `a concurrent assignment end is not recorded or notified twice`() {
        runBlocking {
            val vehicleRepository = FakeVehicleRepository()
            val vehicle =
                checkNotNull(
                    vehicleRepository.create(
                        companyId = 1,
                        label = "Test vehicle",
                        licensePlate = "STALE-2",
                    ),
                )
            val membershipRepository = FakeCompanyMembershipRepository()
            membershipRepository.seed(companyId = 1, userId = 8, role = CompanyRole.MEMBER)
            val assignment =
                VehicleAssignment(
                    id = 4,
                    vehicleId = vehicle.id,
                    vendorUserId = 8,
                    startedAt = Instant.EPOCH,
                )
            val repository = FakeVehicleAssignmentRepository(listOf(assignment), endSucceeds = false)
            val syncService = FakeSyncService()
            val hub = RecordingVehicleLocationHub()
            val backgroundScope = ApplicationBackgroundScope()
            val reaper =
                VehicleAssignmentStaleSessionReaper(
                    vehicleAssignmentRepository = repository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = syncService,
                    hub = hub,
                    tx = InlineTransactionalRunner,
                    backgroundScope = backgroundScope,
                    inactivityWindow = 1.milliseconds,
                )

            try {
                val endedCount = reaper.expireStaleAssignments()

                assertEquals(0, endedCount)
                assertTrue(syncService.recorded.isEmpty())
                assertTrue(hub.endedAssignments.isEmpty())
            } finally {
                backgroundScope.cancel()
            }
        }
    }

    @Test
    fun `a stale backlog is drained across batches in one run`() {
        runBlocking {
            val vehicleRepository = FakeVehicleRepository()
            val vehicle =
                checkNotNull(
                    vehicleRepository.create(
                        companyId = 1,
                        label = "Backlog vehicle",
                        licensePlate = "STALE-BACKLOG",
                    ),
                )
            val membershipRepository = FakeCompanyMembershipRepository()
            membershipRepository.seed(companyId = 1, userId = 8, role = CompanyRole.MEMBER)
            val assignments =
                (1L..105L).map { id ->
                    VehicleAssignment(
                        id = id,
                        vehicleId = vehicle.id,
                        vendorUserId = 8,
                        startedAt = Instant.EPOCH,
                    )
                }
            val repository = FakeVehicleAssignmentRepository(assignments)
            val syncService = FakeSyncService()
            val hub = RecordingVehicleLocationHub()
            val backgroundScope = ApplicationBackgroundScope()
            val reaper =
                VehicleAssignmentStaleSessionReaper(
                    vehicleAssignmentRepository = repository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = syncService,
                    hub = hub,
                    tx = InlineTransactionalRunner,
                    backgroundScope = backgroundScope,
                    inactivityWindow = 1.milliseconds,
                )

            try {
                assertEquals(105, reaper.expireStaleAssignments())

                assertEquals(105, repository.endedAssignmentIds.size)
                val notifiedEntityIds =
                    syncService.recorded
                        .map { it.entityId }
                        .distinct()
                assertEquals(105, notifiedEntityIds.size)
                assertEquals(105, hub.endedAssignments.size)
            } finally {
                backgroundScope.cancel()
            }
        }
    }

    @Test
    fun `batches per run are bounded and the remainder stays for the next run`() {
        runBlocking {
            val vehicleRepository = FakeVehicleRepository()
            val vehicle =
                checkNotNull(
                    vehicleRepository.create(
                        companyId = 1,
                        label = "Bounded backlog vehicle",
                        licensePlate = "STALE-BOUNDED",
                    ),
                )
            val membershipRepository = FakeCompanyMembershipRepository()
            membershipRepository.seed(companyId = 1, userId = 8, role = CompanyRole.MEMBER)
            val assignments =
                (1L..105L).map { id ->
                    VehicleAssignment(
                        id = id,
                        vehicleId = vehicle.id,
                        vendorUserId = 8,
                        startedAt = Instant.EPOCH,
                    )
                }
            val repository = FakeVehicleAssignmentRepository(assignments)
            val backgroundScope = ApplicationBackgroundScope()
            val reaper =
                VehicleAssignmentStaleSessionReaper(
                    vehicleAssignmentRepository = repository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = RecordingVehicleLocationHub(),
                    tx = InlineTransactionalRunner,
                    backgroundScope = backgroundScope,
                    inactivityWindow = 1.milliseconds,
                    maxBatchesPerRun = 1,
                )

            try {
                assertEquals(100, reaper.expireStaleAssignments())
                assertEquals(5, reaper.expireStaleAssignments())
            } finally {
                backgroundScope.cancel()
            }
        }
    }

    @Test
    fun `start applies initialDelay and per-sweep jitter before running periodic sweeps`() =
        runBlocking {
            val sweepReady = CompletableDeferred<Unit>()
            val sweepCalls = AtomicInteger(0)
            val jitterCalls = AtomicInteger(0)
            val repository =
                object : VehicleAssignmentRepository by FakeVehicleAssignmentRepository(emptyList()) {
                    override suspend fun findStaleActiveBefore(
                        cutoff: Instant,
                        limit: Int,
                    ): List<VehicleAssignment> {
                        if (sweepCalls.incrementAndGet() >= 1) sweepReady.complete(Unit)
                        return emptyList()
                    }
                }
            val backgroundScope = ApplicationBackgroundScope()
            val reaper =
                VehicleAssignmentStaleSessionReaper(
                    vehicleAssignmentRepository = repository,
                    vehicleRepository = FakeVehicleRepository(),
                    membershipRepository = FakeCompanyMembershipRepository(),
                    syncService = FakeSyncService(),
                    hub = RecordingVehicleLocationHub(),
                    tx = InlineTransactionalRunner,
                    backgroundScope = backgroundScope,
                    checkInterval = 10.milliseconds,
                    inactivityWindow = 1.hours,
                    initialDelay = 30.milliseconds,
                    sweepJitter = {
                        jitterCalls.incrementAndGet()
                        5.milliseconds
                    },
                )

            try {
                assertFailsWith<IllegalArgumentException> {
                    VehicleAssignmentStaleSessionReaper(
                        vehicleAssignmentRepository = repository,
                        vehicleRepository = FakeVehicleRepository(),
                        membershipRepository = FakeCompanyMembershipRepository(),
                        syncService = FakeSyncService(),
                        hub = RecordingVehicleLocationHub(),
                        tx = InlineTransactionalRunner,
                        backgroundScope = backgroundScope,
                        initialDelay = (-1).milliseconds,
                    )
                }
                reaper.start()
                delay(20.milliseconds)
                assertEquals(0, sweepCalls.get(), "sweep must wait for initialDelay")
                withTimeout(2_000) { sweepReady.await() }
                assertTrue(jitterCalls.get() >= 1, "periodic sweep must invoke sweepJitter")
            } finally {
                reaper.stop()
                backgroundScope.cancel()
            }
        }

    @Test
    fun `stale assignment reaping computes shiftDurationSeconds subtracting pause intervals`() =
        runBlocking {
            val start = Instant.parse("2026-12-26T00:00:00Z")
            val databaseTime = start.plusSeconds(45_000)
            val vehicleRepository = FakeVehicleRepository()
            val vehicle =
                checkNotNull(
                    vehicleRepository.create(
                        companyId = 1,
                        label = "Test vehicle",
                        licensePlate = "STALE-DUR-1",
                    ),
                )
            val membershipRepository = FakeCompanyMembershipRepository()
            membershipRepository.seed(companyId = 1, userId = 8, role = CompanyRole.MEMBER)
            val assignment =
                VehicleAssignment(
                    id = 77L,
                    vehicleId = vehicle.id,
                    vendorUserId = 8,
                    startedAt = start,
                )
            val repository =
                FakeVehicleAssignmentRepository(
                    staleAssignments = listOf(assignment),
                    databaseTime = databaseTime,
                    pauseIntervals =
                        listOf(
                            VehicleAssignmentPauseInterval(
                                id = 1L,
                                assignmentId = assignment.id,
                                companyId = 1L,
                                pausedAt = start.plusSeconds(1_000),
                                resumedAt = start.plusSeconds(6_000),
                            ),
                        ),
                )
            val backgroundScope = ApplicationBackgroundScope()
            val reaper =
                VehicleAssignmentStaleSessionReaper(
                    vehicleAssignmentRepository = repository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = RecordingVehicleLocationHub(),
                    tx = InlineTransactionalRunner,
                    backgroundScope = backgroundScope,
                    inactivityWindow = 1.milliseconds,
                )

            try {
                assertEquals(1, reaper.expireStaleAssignments())
                assertEquals(listOf<Long?>(40_000L), repository.recordedShiftDurations)
            } finally {
                backgroundScope.cancel()
            }
        }
}

private class FakeVehicleAssignmentRepository(
    staleAssignments: List<VehicleAssignment>,
    private val endSucceeds: Boolean = true,
    private val databaseTime: Instant = Instant.now(),
    private val pauseIntervals: List<VehicleAssignmentPauseInterval> = emptyList(),
) : VehicleAssignmentRepository {
    private val activeAssignments = staleAssignments.toMutableList()
    val endedAssignmentIds = mutableListOf<Long>()
    val recordedShiftDurations = mutableListOf<Long?>()
    var lastRequestedCutoff: Instant? = null
        private set
    var lastRequestedLimit: Int? = null
        private set

    override suspend fun currentDatabaseTime(): Instant = databaseTime

    override suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment? = error("not exercised")

    override suspend fun findActiveDetailsForVendor(vendorUserId: Long): ActiveVehicleAssignment? =
        error("not exercised")

    override suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment? = error("not exercised")

    override suspend fun findAllForCompany(companyId: Long): List<VehicleAssignment> = error("not exercised")

    override suspend fun findAllForVendor(vendorUserId: Long): List<VehicleAssignment> =
        activeAssignments.filter { it.vendorUserId == vendorUserId }.sortedBy(VehicleAssignment::id)

    override suspend fun findStaleActiveBefore(
        cutoff: Instant,
        limit: Int,
    ): List<VehicleAssignment> {
        lastRequestedCutoff = cutoff
        lastRequestedLimit = limit
        return activeAssignments.take(limit)
    }

    override suspend fun startAssignment(
        vehicleId: Long,
        vendorUserId: Long,
        startedAt: Instant,
    ): VehicleAssignment? = error("not exercised")

    override suspend fun startAssignment(
        vehicleId: Long,
        vendorUserId: Long,
        startedAt: Instant,
        locationSharingConsentedAt: Instant?,
    ): VehicleAssignment? = error("not exercised")

    override suspend fun startAssignment(
        vehicleId: Long,
        vendorUserId: Long,
        startedAt: Instant,
        locationSharingConsentedAt: Instant?,
        sessionFamilyId: String?,
        actorCapacity: DriverActorCapacity,
        isDriverContactSharingEnabled: Boolean,
    ): VehicleAssignment? = error("not exercised")

    override suspend fun findPauseIntervals(assignmentId: Long): List<VehicleAssignmentPauseInterval> =
        pauseIntervals.filter { it.assignmentId == assignmentId }

    override suspend fun endAssignment(
        id: Long,
        endedAt: Instant,
    ): Boolean = endAssignment(id = id, endedAt = endedAt, shiftDurationSeconds = null)

    override suspend fun endAssignment(
        id: Long,
        endedAt: Instant,
        shiftDurationSeconds: Long?,
    ): Boolean {
        if (!endSucceeds) return false
        val removed = activeAssignments.removeAll { it.id == id }
        if (!removed) return false
        endedAssignmentIds += id
        recordedShiftDurations += shiftDurationSeconds
        return true
    }
}

private class RecordingVehicleLocationHub : VehicleLocationHub {
    val endedAssignments = mutableListOf<Pair<Long, Long>>()

    override fun publish(update: VehicleLocationUpdate) = error("not exercised")

    override fun markOffline(vehicleId: Long) = error("use the assignment-scoped overload")

    override fun markOffline(
        vehicleId: Long,
        assignmentId: Long,
    ): Boolean {
        endedAssignments += vehicleId to assignmentId
        return true
    }

    override fun lastKnownLocation(vehicleId: Long): VehicleLocationUpdate? = error("not exercised")

    override fun subscribeNear(
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): Flow<VehicleLiveEvent> = emptyFlow()

    override fun snapshotNear(
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): List<VehicleLocationUpdate> = error("not exercised")
}

private object InlineTransactionalRunner : TransactionalRunner {
    override suspend fun <T> transactional(block: suspend () -> T): T = block()

    override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T = block().value
}
