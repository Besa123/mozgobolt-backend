/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.service

import com.mozgobolt.core.data.media.MediaDeletionOutboxRepositoryI
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.audit.NoOpSecurityAuditLog
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.data.repository.CompanyMembershipRepositoryI
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.domain.renameCompany
import com.mozgobolt.feature.company.service.CompanyServiceI
import com.mozgobolt.feature.companyFavorite.data.repository.CompanyFavoriteRepositoryI
import com.mozgobolt.feature.sync.data.database.SyncHintOutboxTable
import com.mozgobolt.feature.sync.data.repository.SyncHintOutboxRepositoryI
import com.mozgobolt.feature.sync.data.repository.SyncRepositoryI
import com.mozgobolt.feature.sync.domain.SyncHintTransport
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncEvent
import com.mozgobolt.feature.sync.domain.model.SyncHint
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicle.domain.model.VehicleUpdate
import com.mozgobolt.feature.vehicle.service.FakeImageSanitizer
import com.mozgobolt.feature.vehicle.service.FakeImageStorage
import com.mozgobolt.feature.vehicle.service.FakeVirusScanner
import com.mozgobolt.feature.vehicle.service.VehicleServiceI
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleAssignment.service.VehicleAssignmentServiceI
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationHistoryOutboxRepositoryI
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationRepositoryI
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

private const val COMPANY_COUNT = 20
private const val EMPLOYEES_PER_COMPANY = 10
private const val INITIAL_VEHICLES_PER_COMPANY = 5
private const val DEVICE_PAGE_SIZE = 3
private const val DEVICE_SYNC_CONCURRENCY = 20

private val DELIVERY_TARGETS = setOf(SyncHintDeliveryTarget.FCM, SyncHintDeliveryTarget.PUBNUB)
private val logger = KotlinLogging.logger {}

class MultiCompanyOfflineSyncRealDatabaseTest {
    private enum class DeviceKind {
        ANDROID,
        IPHONE,
    }

    private data class CompanyFleet(
        val companyId: Long,
        val adminUserId: Long,
        val employeeUserIds: List<Long>,
        val removedEmployeeUserId: Long,
        val vehicleIds: List<Long>,
    )

    private data class Scenario(
        val tx: TransactionalRunner,
        val fleets: List<CompanyFleet>,
        val outsiderUserId: Long,
        val syncService: SyncServiceI,
        val companyService: CompanyServiceI,
        val vehicleService: VehicleServiceI,
        val outboxRepository: SyncHintOutboxRepositoryI,
    )

    private class DeviceCursor(
        val userId: Long,
        val kind: DeviceKind,
        var offline: Boolean = false,
        var cursor: Long = 0,
        val appliedEvents: MutableList<SyncEvent> = mutableListOf(),
    ) {
        fun isOnline(): Boolean = !offline
    }

    private data class OutboxReference(
        val userId: Long,
        val eventId: Long,
        val target: SyncHintDeliveryTarget,
    )

    private data class MeasuredBlock<T>(
        val value: T,
        val elapsed: Duration,
    )

    private data class InitialMutationMeasurements(
        val fleet: CompanyFleet,
        val companyRename: Duration,
        val vehicleUpdate: Duration,
        val vehicleCreate: Duration,
    )

    private data class DevicePullMeasurement(
        val elapsed: Duration,
        val pageCount: Int,
        val eventCount: Int,
    )

    private data class PublishedHint(
        val userId: Long,
        val eventId: Long,
    )

    private class RecordingSyncHintTransport(
        override val target: SyncHintDeliveryTarget,
    ) : SyncHintTransport {
        val published = ConcurrentLinkedQueue<PublishedHint>()

        override suspend fun publish(
            userId: Long,
            hint: SyncHint,
        ) {
            published += PublishedHint(userId, hint.eventId)
        }
    }

    @Test
    fun `many companies isolate multi-device cursors and offline devices catch up after removal`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            logger.info {
                "SYNC_PERF scenario=20-company-fleet companies=$COMPANY_COUNT " +
                    "employees=${COMPANY_COUNT * EMPLOYEES_PER_COMPANY} " +
                    "initial_vehicles=${COMPANY_COUNT * INITIAL_VEHICLES_PER_COMPANY} " +
                    "online_android_cursors=${COMPANY_COUNT * EMPLOYEES_PER_COMPANY} " +
                    "offline_iphone_cursors=$COMPANY_COUNT " +
                    "jvm_processors=${Runtime.getRuntime().availableProcessors()} transport=recording"
            }
            val scenario = createScenario(tx)
            val initialMutations = measureSuspendBlock { performInitialChanges(scenario) }
            val initialMutationMeasurements = initialMutations.value
            val fleetsAfterInitialChanges = initialMutationMeasurements.map(InitialMutationMeasurements::fleet)
            logPhaseThroughput("initial_mutations", initialMutations.elapsed, COMPANY_COUNT * 3)
            logLatencyDistribution(
                "company_rename",
                initialMutationMeasurements.map(InitialMutationMeasurements::companyRename),
            )
            logLatencyDistribution(
                "vehicle_update",
                initialMutationMeasurements.map(InitialMutationMeasurements::vehicleUpdate),
            )
            logLatencyDistribution(
                "vehicle_create",
                initialMutationMeasurements.map(InitialMutationMeasurements::vehicleCreate),
            )
            val androidDevices =
                fleetsAfterInitialChanges.flatMap { fleet ->
                    fleet.employeeUserIds.map { userId -> DeviceCursor(userId, DeviceKind.ANDROID) }
                }
            val offlineIphones =
                fleetsAfterInitialChanges.map { fleet ->
                    DeviceCursor(
                        userId = fleet.removedEmployeeUserId,
                        kind = DeviceKind.IPHONE,
                        offline = true,
                    )
                }
            assertEquals(COMPANY_COUNT * EMPLOYEES_PER_COMPANY, androidDevices.size)
            assertEquals(COMPANY_COUNT, offlineIphones.size)

            val initialOnlinePulls =
                measureSuspendBlock { synchronizeOnlineDevices(scenario.syncService, androidDevices) }
            logDevicePullPhase("online_initial_catchup", initialOnlinePulls)

            val removals = measureSuspendBlock { removeDualDeviceEmployees(scenario, fleetsAfterInitialChanges) }
            logPhaseThroughput("membership_removals", removals.elapsed, removals.value.size)
            logLatencyDistribution("membership_removal", removals.value)
            val removalCursorPulls =
                measureSuspendBlock { synchronizeOnlineDevices(scenario.syncService, androidDevices) }
            logDevicePullPhase("online_membership_tombstones", removalCursorPulls)
            val cursorsAfterRemoval = androidDevices.associate { it.userId to it.cursor }

            val finalRenames = measureSuspendBlock { renameRemainingCompanies(scenario, fleetsAfterInitialChanges) }
            logPhaseThroughput("post_removal_renames", finalRenames.elapsed, finalRenames.value.size)
            logLatencyDistribution("post_removal_rename", finalRenames.value)
            val finalOnlinePulls =
                measureSuspendBlock { synchronizeOnlineDevices(scenario.syncService, androidDevices) }
            logDevicePullPhase("online_final_changes", finalOnlinePulls)

            offlineIphones.forEach { it.offline = false }
            val offlineCatchUp =
                measureSuspendBlock { synchronizeOnlineDevices(scenario.syncService, offlineIphones) }
            logDevicePullPhase("offline_iphone_reconnect", offlineCatchUp)

            val androidByUser = androidDevices.associateBy(DeviceCursor::userId)
            val iphoneByUser = offlineIphones.associateBy(DeviceCursor::userId)
            fleetsAfterInitialChanges.forEach { fleet ->
                assertFleetHistory(
                    syncService = scenario.syncService,
                    fleet = fleet,
                    androidDevice = checkNotNull(androidByUser[fleet.removedEmployeeUserId]),
                    iphoneDevice = checkNotNull(iphoneByUser[fleet.removedEmployeeUserId]),
                    cursorAfterRemoval = cursorsAfterRemoval.getValue(fleet.removedEmployeeUserId),
                )
                fleet.employeeUserIds
                    .filterNot { it == fleet.removedEmployeeUserId }
                    .forEach { userId ->
                        assertMemberHistory(fleet, checkNotNull(androidByUser[userId]))
                    }
            }

            val outboxSnapshot = measureSuspendBlock { assertOutboxScope(scenario, androidDevices) }
            logPhaseThroughput("outbox_queue_snapshot", outboxSnapshot.elapsed, outboxSnapshot.value.size)
            val outboxReferences = outboxSnapshot.value
            val fcm = RecordingSyncHintTransport(SyncHintDeliveryTarget.FCM)
            val pubNub = RecordingSyncHintTransport(SyncHintDeliveryTarget.PUBNUB)
            val backgroundScope = ApplicationBackgroundScope(Dispatchers.IO)
            val worker =
                SyncHintOutboxWorker(
                    repository = scenario.outboxRepository,
                    tx = scenario.tx,
                    transports = listOf(fcm, pubNub),
                    backgroundScope = backgroundScope,
                    batchSize = 32,
                )
            try {
                val outboxDrain =
                    measureSuspendBlock {
                        withTimeout(120.seconds) { drainOutbox(worker) }
                    }
                logPhaseThroughput("outbox_drain_recording_transports", outboxDrain.elapsed, outboxDrain.value)
                assertEquals(outboxReferences.size, outboxDrain.value)
                val fcmJobs =
                    outboxReferences
                        .filter { it.target == SyncHintDeliveryTarget.FCM }
                        .map { it.userId to it.eventId }
                        .toSet()
                val pubNubJobs =
                    outboxReferences
                        .filter { it.target == SyncHintDeliveryTarget.PUBNUB }
                        .map { it.userId to it.eventId }
                        .toSet()
                val fcmHints = fcm.published.map { it.userId to it.eventId }
                val pubNubHints = pubNub.published.map { it.userId to it.eventId }
                assertDeliveredJobs(fcmJobs, fcmHints)
                assertDeliveredJobs(pubNubJobs, pubNubHints)
                logger.info {
                    "SYNC_PERF scenario=20-company-fleet outbox_batch_size=32 " +
                        "outbox_jobs=${outboxReferences.size} " +
                        "fcm_hints=${fcmHints.size} pubnub_hints=${pubNubHints.size}"
                }
            } finally {
                backgroundScope.cancelAndJoin()
            }
        }
    }

    private suspend fun createScenario(tx: TransactionalRunner): Scenario {
        val companyRepository = CompanyRepositoryI()
        val membershipRepository = CompanyMembershipRepositoryI()
        val vehicleRepository = VehicleRepositoryI()
        val userRepository = UserRepositoryI()
        val (fleets, outsiderUserId) =
            tx.transactional {
                val fleets =
                    (0 until COMPANY_COUNT).map { companyIndex ->
                        val company =
                            companyRepository.create(
                                name = "Multi-company sync $companyIndex",
                                inviteCode =
                                    SecureTokenGenerator.generate(
                                        CompanyConstraints.INVITE_CODE_BYTE_LENGTH,
                                    ),
                            )
                        val employees =
                            (0 until EMPLOYEES_PER_COMPANY).map { employeeIndex ->
                                val employee =
                                    checkNotNull(
                                        userRepository.createUser(
                                            email = "multi-sync-$companyIndex-$employeeIndex@example.test",
                                            password = "test-hash",
                                            name = "Company $companyIndex employee $employeeIndex",
                                            role = UserRole.VENDOR,
                                        ),
                                    )
                                val role =
                                    if (employeeIndex == 0) {
                                        CompanyRole.ADMIN
                                    } else {
                                        CompanyRole.MEMBER
                                    }
                                checkNotNull(membershipRepository.addIfAbsent(company.id, employee.id, role))
                                employee.id
                            }
                        val vehicleIds =
                            (0 until INITIAL_VEHICLES_PER_COMPANY).map { vehicleIndex ->
                                checkNotNull(
                                    vehicleRepository.create(
                                        companyId = company.id,
                                        label = "Company $companyIndex vehicle $vehicleIndex",
                                        licensePlate = vehiclePlate(companyIndex, vehicleIndex, "A"),
                                    ),
                                ).id
                            }
                        CompanyFleet(
                            companyId = company.id,
                            adminUserId = employees.first(),
                            employeeUserIds = employees,
                            removedEmployeeUserId = employees.last(),
                            vehicleIds = vehicleIds,
                        )
                    }
                val outsider =
                    checkNotNull(
                        userRepository.createUser(
                            email = "multi-sync-outsider@example.test",
                            password = "test-hash-outsider",
                            name = "Unrelated vendor",
                            role = UserRole.VENDOR,
                        ),
                    )
                fleets to outsider.id
            }

        val outboxRepository = SyncHintOutboxRepositoryI()
        val syncService =
            SyncServiceI(
                syncRepository = SyncRepositoryI(),
                tx = tx,
                syncHintOutboxRepository = outboxRepository,
                syncHintDeliveryTargets = DELIVERY_TARGETS,
            )
        val assignmentService =
            VehicleAssignmentServiceI(
                vehicleAssignmentRepository = VehicleAssignmentRepositoryI(),
                companyRepository = companyRepository,
                vehicleRepository = vehicleRepository,
                membershipRepository = membershipRepository,
                syncService = syncService,
                hub = NoOpVehicleLocationHub(),
                tx = tx,
                vehicleLocationRepository = VehicleLocationRepositoryI(),
                vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
            )
        val companyService =
            CompanyServiceI(
                companyRepository = companyRepository,
                membershipRepository = membershipRepository,
                companyFavoriteRepository = CompanyFavoriteRepositoryI(),
                vehicleRepository = vehicleRepository,
                vehicleAssignmentService = assignmentService,
                syncService = syncService,
                tx = tx,
                mediaDeletionOutboxRepository = MediaDeletionOutboxRepositoryI(),
                auditLog = NoOpSecurityAuditLog,
                idempotencyEraser = {},
            )
        val vehicleService =
            VehicleServiceI(
                companyRepository = companyRepository,
                vehicleRepository = vehicleRepository,
                membershipRepository = membershipRepository,
                vehicleAssignmentService = assignmentService,
                syncService = syncService,
                imageSanitizer = FakeImageSanitizer(),
                virusScanner = FakeVirusScanner(),
                imageStorage = FakeImageStorage(),
                tx = tx,
                mediaDeletionOutboxRepository = MediaDeletionOutboxRepositoryI(),
                vehicleLocationHub = NoOpVehicleLocationHub(),
            )

        return Scenario(tx, fleets, outsiderUserId, syncService, companyService, vehicleService, outboxRepository)
    }

    private suspend fun performInitialChanges(scenario: Scenario): List<InitialMutationMeasurements> =
        withTimeout(60.seconds) {
            coroutineScope {
                scenario.fleets
                    .mapIndexed { companyIndex, fleet ->
                        async(Dispatchers.IO) {
                            val rename =
                                measureSuspendBlock {
                                    scenario.companyService
                                        .renameCompany(
                                            adminUserId = fleet.adminUserId,
                                            companyId = fleet.companyId,
                                            newName = "Company $companyIndex initial update",
                                            expectedVersion = 1L,
                                        ).fold(
                                            onSuccess = {},
                                            onError = { fail("initial rename failed: $it") },
                                        )
                                }
                            val vehicleUpdate =
                                measureSuspendBlock {
                                    scenario.vehicleService
                                        .updateVehicle(
                                            adminUserId = fleet.adminUserId,
                                            companyId = fleet.companyId,
                                            vehicleId = fleet.vehicleIds.first(),
                                            update =
                                                VehicleUpdate(
                                                    licensePlate = PatchField.Value(vehiclePlate(companyIndex, 0, "B")),
                                                ),
                                            expectedVersion = 1L,
                                        ).fold(
                                            onSuccess = {},
                                            onError = { fail("vehicle update failed: $it") },
                                        )
                                }
                            val addedVehicle =
                                measureSuspendBlock {
                                    scenario.vehicleService
                                        .createVehicle(
                                            adminUserId = fleet.adminUserId,
                                            companyId = fleet.companyId,
                                            label = "Company $companyIndex added vehicle",
                                            licensePlate =
                                                vehiclePlate(
                                                    companyIndex,
                                                    INITIAL_VEHICLES_PER_COMPANY,
                                                    "N",
                                                ),
                                        ).fold(
                                            onSuccess = { it },
                                            onError = { fail("vehicle creation failed: $it") },
                                        )
                                }
                            InitialMutationMeasurements(
                                fleet = fleet.copy(vehicleIds = fleet.vehicleIds + addedVehicle.value.id),
                                companyRename = rename.elapsed,
                                vehicleUpdate = vehicleUpdate.elapsed,
                                vehicleCreate = addedVehicle.elapsed,
                            )
                        }
                    }.awaitAll()
            }
        }

    private suspend fun removeDualDeviceEmployees(
        scenario: Scenario,
        fleets: List<CompanyFleet>,
    ): List<Duration> =
        withTimeout(60.seconds) {
            coroutineScope {
                fleets
                    .map { fleet ->
                        async(Dispatchers.IO) {
                            measureSuspendBlock {
                                scenario.companyService
                                    .removeMember(
                                        adminUserId = fleet.adminUserId,
                                        companyId = fleet.companyId,
                                        targetUserId = fleet.removedEmployeeUserId,
                                    ).fold(
                                        onSuccess = {},
                                        onError = { fail("member removal failed: $it") },
                                    )
                            }.elapsed
                        }
                    }.awaitAll()
            }
        }

    private suspend fun renameRemainingCompanies(
        scenario: Scenario,
        fleets: List<CompanyFleet>,
    ): List<Duration> =
        withTimeout(60.seconds) {
            coroutineScope {
                fleets
                    .mapIndexed { companyIndex, fleet ->
                        async(Dispatchers.IO) {
                            measureSuspendBlock {
                                scenario.companyService
                                    .renameCompany(
                                        adminUserId = fleet.adminUserId,
                                        companyId = fleet.companyId,
                                        newName = "Company $companyIndex final update",
                                        expectedVersion = 2L,
                                    ).fold(
                                        onSuccess = {},
                                        onError = { fail("post-removal rename failed: $it") },
                                    )
                            }.elapsed
                        }
                    }.awaitAll()
            }
        }

    private suspend fun synchronizeOnlineDevices(
        syncService: SyncServiceI,
        devices: List<DeviceCursor>,
    ): List<DevicePullMeasurement> {
        val measurements = mutableListOf<DevicePullMeasurement>()
        devices
            .filter(DeviceCursor::isOnline)
            .chunked(DEVICE_SYNC_CONCURRENCY)
            .forEach { batch ->
                measurements +=
                    withTimeout(30.seconds) {
                        coroutineScope {
                            batch
                                .map { device ->
                                    async(Dispatchers.IO) { pullUntilCurrent(syncService, device) }
                                }.awaitAll()
                        }
                    }
            }
        return measurements
    }

    private suspend fun pullUntilCurrent(
        syncService: SyncServiceI,
        device: DeviceCursor,
    ): DevicePullMeasurement {
        val startedAt = TimeSource.Monotonic.markNow()
        var pageCount = 0
        var eventCount = 0
        while (true) {
            val page = syncService.changesSince(device.userId, device.cursor, DEVICE_PAGE_SIZE)
            pageCount++
            if (page.events.isEmpty()) {
                assertEquals(device.cursor, page.nextCursor)
                return DevicePullMeasurement(startedAt.elapsedNow(), pageCount, eventCount)
            }

            assertEquals(page.events.last().id, page.nextCursor)
            assertTrue(page.events.all { it.userId == device.userId })
            assertTrue(page.events.zipWithNext().all { (first, second) -> first.id < second.id })
            device.appliedEvents += page.events
            eventCount += page.events.size
            device.cursor = page.nextCursor
            if (page.events.size < DEVICE_PAGE_SIZE) {
                return DevicePullMeasurement(startedAt.elapsedNow(), pageCount, eventCount)
            }
        }
    }

    private suspend fun assertFleetHistory(
        syncService: SyncServiceI,
        fleet: CompanyFleet,
        androidDevice: DeviceCursor,
        iphoneDevice: DeviceCursor,
        cursorAfterRemoval: Long,
    ) {
        assertEquals(DeviceKind.ANDROID, androidDevice.kind)
        assertEquals(DeviceKind.IPHONE, iphoneDevice.kind)
        assertEquals(androidDevice.appliedEvents.map(SyncEvent::id), iphoneDevice.appliedEvents.map(SyncEvent::id))
        assertEquals(androidDevice.cursor, iphoneDevice.cursor)
        assertMemberHistory(fleet, androidDevice)

        val removalEventId =
            androidDevice.appliedEvents
                .single {
                    it.entityType == SyncEntityType.COMPANY_MEMBERSHIP &&
                        it.operation == SyncOperation.DELETE
                }.id
        assertEquals(cursorAfterRemoval, removalEventId)
        val postRemovalPage = syncService.changesSince(androidDevice.userId, removalEventId, limit = 10)
        assertTrue(postRemovalPage.events.isEmpty())
        assertEquals(removalEventId, postRemovalPage.nextCursor)
    }

    private fun assertMemberHistory(
        fleet: CompanyFleet,
        device: DeviceCursor,
    ) {
        val wasRemoved = device.userId == fleet.removedEmployeeUserId
        val events = device.appliedEvents
        assertEquals(if (wasRemoved) 4 else 5, events.size)
        assertTrue(events.all { it.userId == device.userId })
        assertTrue(
            events.all { event -> isExpectedMemberEvent(event, fleet) },
            "device ${device.kind} for user ${device.userId} must not receive another company's entities",
        )
        assertEquals(2, events.count { it.entityType == SyncEntityType.VEHICLE })
        assertEquals(
            if (wasRemoved) 1 else 2,
            events.count { it.entityType == SyncEntityType.COMPANY },
        )
        assertEquals(
            1,
            events.count {
                it.entityType == SyncEntityType.COMPANY_MEMBERSHIP &&
                    it.operation == SyncOperation.DELETE
            },
        )
    }

    private fun isExpectedMemberEvent(
        event: SyncEvent,
        fleet: CompanyFleet,
    ): Boolean =
        when (event.entityType) {
            SyncEntityType.COMPANY -> {
                event.entityId == fleet.companyId && event.operation == SyncOperation.UPSERT
            }

            SyncEntityType.COMPANY_MEMBERSHIP -> {
                event.entityId == fleet.companyId && event.operation == SyncOperation.DELETE
            }

            SyncEntityType.VEHICLE -> {
                event.entityId in fleet.vehicleIds && event.operation == SyncOperation.UPSERT
            }

            null,
            SyncEntityType.VEHICLE_ASSIGNMENT,
            SyncEntityType.COMPANY_FAVORITE,
            SyncEntityType.USER_SAVED_LOCATION,
            SyncEntityType.USER_PROFILE,
            -> {
                false
            }
        }

    private suspend fun assertOutboxScope(
        scenario: Scenario,
        androidDevices: List<DeviceCursor>,
    ): List<OutboxReference> {
        val userEvents =
            androidDevices.associate { device ->
                device.userId to device.appliedEvents.map(SyncEvent::id).toSet()
            }
        val outboxRows =
            scenario.tx.transactional {
                SyncHintOutboxTable
                    .selectAll()
                    .map { row ->
                        OutboxReference(
                            userId = row[SyncHintOutboxTable.userId],
                            eventId = row[SyncHintOutboxTable.eventId],
                            target = row[SyncHintOutboxTable.target],
                        )
                    }
            }
        val expectedEventCount =
            COMPANY_COUNT *
                (
                    3 * EMPLOYEES_PER_COMPANY +
                        EMPLOYEES_PER_COMPANY +
                        (EMPLOYEES_PER_COMPANY - 1)
                )
        assertEquals(expectedEventCount * DELIVERY_TARGETS.size, outboxRows.size)
        assertTrue(
            outboxRows.all { row ->
                row.userId in userEvents &&
                    row.eventId in userEvents.getValue(row.userId) &&
                    row.target in DELIVERY_TARGETS
            },
            "each transport job must match an event visible to that user",
        )
        assertTrue(outboxRows.none { it.userId == scenario.outsiderUserId })
        assertTrue(
            scenario.syncService
                .changesSince(scenario.outsiderUserId, cursor = 0, limit = null)
                .events
                .isEmpty(),
        )
        return outboxRows
    }

    private fun assertDeliveredJobs(
        expectedJobs: Set<Pair<Long, Long>>,
        publishedHints: List<Pair<Long, Long>>,
    ) {
        val publishedJobs = publishedHints.toSet()
        assertEquals(publishedHints.size, publishedJobs.size)
        assertEquals(expectedJobs, publishedJobs)
    }

    private suspend fun drainOutbox(worker: SyncHintOutboxWorker): Int {
        var delivered = 0
        repeat(100) {
            val claimed = worker.processAvailableOnce()
            if (claimed == 0) return delivered
            delivered += claimed
        }
        error("Outbox did not drain within the bounded 100-batch measurement window")
    }

    private suspend fun <T> measureSuspendBlock(block: suspend () -> T): MeasuredBlock<T> {
        val startedAt = TimeSource.Monotonic.markNow()
        val value = block()
        return MeasuredBlock(value, startedAt.elapsedNow())
    }

    private fun logPhaseThroughput(
        phase: String,
        elapsed: Duration,
        operationCount: Int,
    ) {
        val seconds = elapsed.toDouble(DurationUnit.SECONDS)
        val operationsPerSecond = operationCount / seconds
        logger.info {
            "SYNC_PERF scenario=20-companies-10-employees phase=$phase " +
                "operations=$operationCount elapsed_ms=${elapsed.toDouble(DurationUnit.MILLISECONDS)} " +
                "operations_per_second=$operationsPerSecond"
        }
    }

    private fun logLatencyDistribution(
        phase: String,
        samples: List<Duration>,
    ) {
        if (samples.isEmpty()) return

        val sorted = samples.sorted()
        logger.info {
            "SYNC_PERF scenario=20-companies-10-employees phase=$phase samples=${sorted.size} " +
                "p50_ms=${percentile(sorted, 0.50).toDouble(DurationUnit.MILLISECONDS)} " +
                "p95_ms=${percentile(sorted, 0.95).toDouble(DurationUnit.MILLISECONDS)} " +
                "max_ms=${sorted.last().toDouble(DurationUnit.MILLISECONDS)}"
        }
    }

    private fun logDevicePullPhase(
        phase: String,
        measurement: MeasuredBlock<List<DevicePullMeasurement>>,
    ) {
        val samples = measurement.value
        logPhaseThroughput(
            phase = phase,
            elapsed = measurement.elapsed,
            operationCount = samples.sumOf(DevicePullMeasurement::pageCount),
        )
        logLatencyDistribution(phase, samples.map(DevicePullMeasurement::elapsed))
        logger.info {
            "SYNC_PERF scenario=20-companies-10-employees phase=$phase " +
                "devices=${samples.size} pages=${samples.sumOf(DevicePullMeasurement::pageCount)} " +
                "events=${samples.sumOf(DevicePullMeasurement::eventCount)}"
        }
    }

    private fun percentile(
        sortedSamples: List<Duration>,
        percentile: Double,
    ): Duration {
        val rank = ceil(sortedSamples.size * percentile).toInt().coerceIn(1, sortedSamples.size)
        return sortedSamples[rank - 1]
    }

    private fun vehiclePlate(
        companyIndex: Int,
        vehicleIndex: Int,
        revision: String,
    ): String = "MC${companyIndex.toString().padStart(2, '0')}V$vehicleIndex$revision"
}
