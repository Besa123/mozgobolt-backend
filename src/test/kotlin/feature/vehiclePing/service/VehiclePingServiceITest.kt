/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehiclePing.service

import com.mozgobolt.core.data.push.FakePushNotificationSender
import com.mozgobolt.core.data.push.InvalidPushTargetException
import com.mozgobolt.core.data.push.PermanentPushDeliveryException
import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_LATITUDE
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_LONGITUDE
import com.mozgobolt.feature.compliance.domain.UserRestrictionChecker
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationRepository
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.deviceInstallation.domain.FakeDeviceInstallationRepository
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallation
import com.mozgobolt.feature.deviceInstallation.service.DeviceInstallationServiceI
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingHub
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingRepository
import com.mozgobolt.feature.vehiclePing.domain.model.PingError
import com.mozgobolt.feature.vehiclePing.domain.model.VehiclePing
import com.mozgobolt.feature.vehiclePing.domain.model.VehiclePingNotification
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.service.H3CellIndexer
import com.mozgobolt.feature.vehicleTracking.service.InMemoryVehicleLocationHub
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.toJavaDuration

// Real Budapest coordinates, matching H3CellIndexerTest's convention — not a cell center, so
// tests asserting "the exact input never reaches the driver" have a genuine, non-trivial input.
private const val BUYER_LATITUDE = 47.4979
private const val BUYER_LONGITUDE = 19.0402

class VehiclePingServiceITest {
    private class FakeVehicleRepository : VehicleRepository {
        private val vehiclesById = mutableMapOf<Long, Vehicle>()
        var findByIdForUpdateCallCount = 0
            private set

        fun seed(id: Long): Vehicle {
            val vehicle =
                Vehicle(
                    id = id,
                    companyId = 1,
                    label = "v$id",
                    licensePlate = "PLATE-$id",
                    pictureUrl = null,
                    createdAt = Instant.now(),
                )
            vehiclesById[id] = vehicle
            return vehicle
        }

        fun seedArchived(id: Long) {
            vehiclesById[id] = seed(id).copy(archivedAt = Instant.parse("2026-01-01T00:00:00Z"))
        }

        fun seedQuarantined(id: Long) {
            vehiclesById[id] =
                seed(id).copy(
                    quarantinedAt = Instant.parse("2026-01-01T00:00:00Z"),
                    quarantineReasonCode = "DSA_ART16",
                )
        }

        override suspend fun create(
            companyId: Long,
            label: String,
            licensePlate: String,
            pictureUrl: String?,
        ) = error("not exercised by this test")

        override suspend fun findById(vehicleId: Long): Vehicle? = vehiclesById[vehicleId]

        override suspend fun findByIdForUpdate(vehicleId: Long): Vehicle? {
            findByIdForUpdateCallCount++
            return findById(vehicleId)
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

        override suspend fun archive(vehicleId: Long) = error("not exercised by this test")

        override suspend fun updatePictureUrl(
            vehicleId: Long,
            pictureUrl: String?,
            pictureStorageKey: String?,
            expectedVersion: Long?,
        ) = error("not exercised by this test")

        override suspend fun clearPhotoConsentAttestedBy(userId: Long) = error("not exercised by this test")
    }

    /** Only [findActiveForVehicle] is exercised by [VehiclePingServiceI] — every other method
     * fails loudly if this test ever starts depending on it, so a future change to what the ping
     * service actually needs from this collaborator can't silently go untested. */
    private class FakeVehicleAssignmentService(
        private val onSeedActive: ((VehicleAssignment, Double, Double) -> Unit)? = null,
    ) : VehicleAssignmentService {
        private val activeByVehicleId = mutableMapOf<Long, VehicleAssignment>()

        fun seedActive(
            vehicleId: Long,
            vendorUserId: Long,
            sharesLocationWithCustomers: Boolean = true,
            latitude: Double = BUYER_LATITUDE,
            longitude: Double = BUYER_LONGITUDE,
        ) {
            val assignment =
                VehicleAssignment(
                    id = vehicleId,
                    vehicleId = vehicleId,
                    vendorUserId = vendorUserId,
                    startedAt = Instant.now(),
                    locationSharingConsentedAt = Instant.EPOCH.takeIf { sharesLocationWithCustomers },
                )
            activeByVehicleId[vehicleId] = assignment
            onSeedActive?.invoke(assignment, latitude, longitude)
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
        ) = error("not exercised by this test")

        override suspend fun endActiveAssignmentForVendorInCompany(
            vendorUserId: Long,
            companyId: Long,
        ) = error("not exercised by this test")

        override suspend fun endAllActiveAssignmentsForCompany(companyId: Long) = error("not exercised by this test")

        override suspend fun findAllForCompany(companyId: Long) = error("not exercised by this test")

        override fun notifyEndedAssignments(assignments: List<VehicleAssignment>) = Unit

        override suspend fun findActiveForVendor(vendorUserId: Long) = error("not exercised by this test")

        override suspend fun findActiveDetailsForVendor(
            vendorUserId: Long,
            sessionFamilyId: String?,
        ): ActiveVehicleAssignment? = error("not exercised by this test")

        override suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment? = activeByVehicleId[vehicleId]
    }

    /** In-memory equivalent of the repository's cooldown query. Concurrency is verified against
     * PostgreSQL in [VehiclePingServiceRealDatabaseTest]. */
    private class FakeVehiclePingRepository(
        private val clock: Clock = Clock.systemUTC(),
    ) : VehiclePingRepository {
        private val pingsByBuyerAndVehicle = mutableMapOf<Pair<Long, Long>, VehiclePing>()

        override suspend fun currentDatabaseTime(): Instant = clock.instant()

        override suspend fun lastSentAt(
            vehicleId: Long,
            buyerUserId: Long,
        ): Instant? = pingsByBuyerAndVehicle[vehicleId to buyerUserId]?.sentAt

        override suspend fun countRecentPingsForVehicle(
            vehicleId: Long,
            since: Instant,
        ): Long =
            pingsByBuyerAndVehicle.values
                .count { it.vehicleId == vehicleId && it.sentAt.isAfter(since) }
                .toLong()

        override suspend fun recordLatest(
            vehicleId: Long,
            buyerUserId: Long,
            sentAt: Instant,
        ): VehiclePing =
            VehiclePing(vehicleId = vehicleId, buyerUserId = buyerUserId, sentAt = sentAt).also {
                pingsByBuyerAndVehicle[vehicleId to buyerUserId] = it
            }

        override suspend fun purgeOlderThan(cutoff: Instant): Int = error("not exercised by this test")

        fun seedPing(
            vehicleId: Long,
            buyerUserId: Long,
            sentAt: Instant,
        ) {
            val ping = VehiclePing(vehicleId = vehicleId, buyerUserId = buyerUserId, sentAt = sentAt)
            pingsByBuyerAndVehicle[vehicleId to buyerUserId] = ping
        }
    }

    private class FakeVehiclePingHub : VehiclePingHub {
        val publishedTo = mutableListOf<Pair<Long, VehiclePingNotification>>()
        var publishFailure: Throwable? = null

        override fun publish(
            vendorUserId: Long,
            notification: VehiclePingNotification,
        ) {
            publishFailure?.let { throw it }
            publishedTo += vendorUserId to notification
        }

        override fun subscribe(vendorUserId: Long) = error("not exercised by this test")
    }

    private class Fixture(
        tx: TransactionalRunner = NoopTransactionalRunner(),
        clock: Clock = Clock.systemUTC(),
        installationServiceOverride: DeviceInstallationService? = null,
        vehicleLocationHub: VehicleLocationHub? = null,
        val restrictedUserIds: MutableSet<Long> = mutableSetOf(),
    ) {
        private val defaultLocationHub = InMemoryVehicleLocationHub(H3CellIndexer())
        private val effectiveLocationHub: VehicleLocationHub = vehicleLocationHub ?: defaultLocationHub
        val vehicleRepository = FakeVehicleRepository()
        val assignmentService =
            FakeVehicleAssignmentService(
                onSeedActive =
                    if (vehicleLocationHub == null) {
                        { assignment, latitude, longitude ->
                            if (assignment.sharesLocationWithCustomers) {
                                val now = Instant.now()
                                defaultLocationHub.publish(
                                    VehicleLocationUpdate(
                                        vehicleId = assignment.vehicleId,
                                        vendorUserId = assignment.vendorUserId,
                                        latitude = latitude,
                                        longitude = longitude,
                                        recordedAt = now,
                                        receivedAt = now,
                                        cellId = CellId(H3CellIndexer().cellFor(latitude, longitude).value),
                                        sharesLocationWithCustomers = true,
                                        assignmentId = assignment.id,
                                    ),
                                )
                            }
                        }
                    } else {
                        null
                    },
            )
        val pingRepository = FakeVehiclePingRepository(clock)
        val hub = FakeVehiclePingHub()
        val deviceInstallationRepository = FakeDeviceInstallationRepository()
        val pushSender = FakePushNotificationSender()
        val deviceInstallationService =
            installationServiceOverride
                ?: DeviceInstallationServiceI(deviceInstallationRepository, NoopTransactionalRunner(), pushSender)
        val cellIndexer = H3CellIndexer(resolution = PING_LOCATION_RESOLUTION)
        val service =
            VehiclePingServiceI(
                pingRepository = pingRepository,
                vehicleRepository = vehicleRepository,
                vehicleAssignmentService = assignmentService,
                pingHub = hub,
                deviceInstallationService = deviceInstallationService,
                cellIndexer = cellIndexer,
                tx = tx,
                vehicleLocationHub = effectiveLocationHub,
                userRestrictionChecker = UserRestrictionChecker { userId -> userId in restrictedUserIds },
            )

        /** Every test that doesn't care about the coarsening itself pings from this fixed,
         * valid, real-world coordinate rather than repeating it at every call site. */
        suspend fun ping(
            buyerUserId: Long,
            vehicleId: Long,
            latitude: Double = BUYER_LATITUDE,
            longitude: Double = BUYER_LONGITUDE,
        ): AppResult<VehiclePing, PingError> =
            service
                .ping(buyerUserId, vehicleId, latitude, longitude)
                .fold(
                    onSuccess = { outcome ->
                        service.dispatchPing(outcome)
                        AppResult.Success(outcome.ping)
                    },
                    onError = { AppResult.Error(it) },
                )
    }

    @Test
    fun `pinging an active vehicle succeeds and notifies the currently-assigned vendor`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)

            val result = fx.ping(buyerUserId = 1, vehicleId = 10)

            val ping = result.fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            assertEquals(10L, ping.vehicleId)
            assertEquals(1L, ping.buyerUserId)
            assertEquals(1, fx.hub.publishedTo.size)
            val (notifiedVendor, notification) = fx.hub.publishedTo.single()
            assertEquals(500L, notifiedVendor)
            assertEquals(10L, notification.vehicleId)
        }
    }

    @Test
    fun `pinging a vehicle that doesn't exist is rejected and nothing is published`() {
        runBlocking {
            val fx = Fixture()

            val result = fx.ping(buyerUserId = 1, vehicleId = 999)

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(PingError.VEHICLE_NOT_FOUND, it)
            })
            assertTrue(fx.hub.publishedTo.isEmpty())
        }
    }

    @Test
    fun `pinging a vehicle with no active assignment is rejected with VEHICLE_NOT_FOUND and nothing is published`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)

            val result = fx.ping(buyerUserId = 1, vehicleId = 10)

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(PingError.VEHICLE_NOT_FOUND, it)
            })
            assertTrue(fx.hub.publishedTo.isEmpty())
        }
    }

    @Test
    fun `a second ping from the same buyer to the same vehicle within the cooldown is rejected`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)
            fx.ping(buyerUserId = 1, vehicleId = 10).fold(onSuccess = {}, onError = { fail("$it") })

            val result = fx.ping(buyerUserId = 1, vehicleId = 10)

            result.fold(onSuccess = { fail("expected COOLDOWN_ACTIVE but got success") }, onError = {
                assertEquals(PingError.COOLDOWN_ACTIVE, it)
            })
            assertEquals(1, fx.hub.publishedTo.size, "only the first, successful ping should have published anything")
        }
    }

    @Test
    fun `a different buyer pinging the same vehicle during another buyer's cooldown is not blocked`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)
            fx.ping(buyerUserId = 1, vehicleId = 10).fold(onSuccess = {}, onError = { fail("$it") })

            val result = fx.ping(buyerUserId = 2, vehicleId = 10)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(2, fx.hub.publishedTo.size)
        }
    }

    @Test
    fun `the same buyer pinging a different vehicle is not blocked by the first vehicle's cooldown`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.vehicleRepository.seed(20)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)
            fx.assignmentService.seedActive(vehicleId = 20, vendorUserId = 600)
            fx.ping(buyerUserId = 1, vehicleId = 10).fold(onSuccess = {}, onError = { fail("$it") })

            val result = fx.ping(buyerUserId = 1, vehicleId = 20)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
        }
    }

    @Test
    fun `a ping sent just before the cooldown elapses is rejected`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)
            val justUnderCooldownAgo = Instant.now().minus(PING_COOLDOWN.toJavaDuration()).plusSeconds(1)
            fx.pingRepository.seedPing(vehicleId = 10, buyerUserId = 1, sentAt = justUnderCooldownAgo)

            val result = fx.ping(buyerUserId = 1, vehicleId = 10)

            result.fold(onSuccess = { fail("expected COOLDOWN_ACTIVE but got success") }, onError = {
                assertEquals(PingError.COOLDOWN_ACTIVE, it)
            })
        }
    }

    @Test
    fun `a ping sent just after the cooldown has elapsed succeeds`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)
            val justOverCooldownAgo = Instant.now().minus(PING_COOLDOWN.toJavaDuration()).minusSeconds(1)
            fx.pingRepository.seedPing(vehicleId = 10, buyerUserId = 1, sentAt = justOverCooldownAgo)

            val result = fx.ping(buyerUserId = 1, vehicleId = 10)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
        }
    }

    @Test
    fun `changing the vehicle's active driver between two pings does not reset the buyer's cooldown`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)
            fx.ping(buyerUserId = 1, vehicleId = 10).fold(onSuccess = {}, onError = { fail("$it") })
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 600) // a different vendor now drives it

            val result = fx.ping(buyerUserId = 1, vehicleId = 10)

            result.fold(onSuccess = { fail("expected COOLDOWN_ACTIVE but got success") }, onError = {
                assertEquals(PingError.COOLDOWN_ACTIVE, it)
            })
        }
    }

    @Test
    fun `a ping exactly at the cooldown cutoff is allowed`() {
        runBlocking {
            val now = Instant.now().plusSeconds(60).truncatedTo(ChronoUnit.MICROS)
            val fx = Fixture(clock = Clock.fixed(now, ZoneOffset.UTC))
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)
            fx.pingRepository.seedPing(
                vehicleId = 10,
                buyerUserId = 1,
                sentAt = now.minus(PING_COOLDOWN.toJavaDuration()),
            )

            fx.ping(buyerUserId = 1, vehicleId = 10).fold(
                onSuccess = {},
                onError = { fail("the exact cooldown boundary should be allowed: $it") },
            )
        }
    }

    @Test
    fun `exact geographic coordinate boundaries can be coarsened and pinged`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(
                vehicleId = 10,
                vendorUserId = 500,
                latitude = 90.0,
                longitude = 180.0,
            )

            val result =
                fx.ping(
                    buyerUserId = 1,
                    vehicleId = 10,
                    latitude = 90.0,
                    longitude = 180.0,
                )

            result.fold(
                onSuccess = {},
                onError = { fail("valid coordinate boundaries should be accepted: $it") },
            )
            assertEquals(1, fx.hub.publishedTo.size)
        }
    }

    @Test
    fun `an archived vehicle is rejected even if a stale active assignment row exists`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seedArchived(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)

            val result = fx.ping(buyerUserId = 1, vehicleId = 10)

            result.fold(
                onSuccess = { fail("an archived vehicle must not accept pings") },
                onError = { assertEquals(PingError.VEHICLE_NOT_FOUND, it) },
            )
            assertTrue(fx.hub.publishedTo.isEmpty())
        }
    }

    @Test
    fun `a transaction commit failure never publishes a transient ping`() {
        runBlocking {
            val fx = Fixture(tx = CommitFailingTransactionalRunner())
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)

            assertFailsWith<IllegalStateException> {
                fx.ping(buyerUserId = 1, vehicleId = 10)
            }

            assertTrue(fx.hub.publishedTo.isEmpty())
        }
    }

    @Test
    fun `a successful ping pushes to every device installation registered for the currently-assigned vendor`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)
            fx.deviceInstallationRepository.seed(userId = 500, installationId = "device-a")
            fx.deviceInstallationRepository.seed(userId = 500, installationId = "device-b")
            fx.deviceInstallationRepository.seed(userId = 999, installationId = "someone-elses-device")

            fx.ping(buyerUserId = 1, vehicleId = 10).fold(onSuccess = {}, onError = { fail("$it") })

            assertEquals(
                setOf("device-a", "device-b"),
                fx.pushSender.sent
                    .map { it.installationId }
                    .toSet(),
            )
        }
    }

    @Test
    fun `a post-commit device lookup failure is logged but does not fail the accepted ping`() {
        runBlocking {
            val failingRepository =
                object : DeviceInstallationRepository by FakeDeviceInstallationRepository() {
                    override suspend fun findAllForUser(userId: Long): List<DeviceInstallation> =
                        throw IOException("simulated device installation lookup failure")
                }
            val installationService =
                DeviceInstallationServiceI(
                    failingRepository,
                    NoopTransactionalRunner(),
                    FakePushNotificationSender(),
                )
            val fx = Fixture(installationServiceOverride = installationService)
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)

            val result = fx.ping(buyerUserId = 1, vehicleId = 10)

            result.fold(onSuccess = {}, onError = { fail("the committed ping should remain accepted: $it") })
            assertNotNull(fx.pingRepository.lastSentAt(vehicleId = 10, buyerUserId = 1))
            assertEquals(1, fx.hub.publishedTo.size)
        }
    }

    @Test
    fun `a live-hub failure does not prevent push fallback or fail the accepted ping`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)
            fx.deviceInstallationRepository.seed(userId = 500, installationId = "device-a")
            fx.hub.publishFailure = IllegalStateException("simulated live hub failure")

            val result = fx.ping(buyerUserId = 1, vehicleId = 10)

            result.fold(onSuccess = {}, onError = { fail("the committed ping should remain accepted: $it") })
            assertNotNull(fx.pingRepository.lastSentAt(vehicleId = 10, buyerUserId = 1))
            assertEquals(1, fx.pushSender.sent.size, "push remains the fallback when the live hub fails")
        }
    }

    private class CommitFailingTransactionalRunner : TransactionalRunner {
        override suspend fun <T> transactional(block: suspend () -> T): T {
            block()
            error("synthetic commit failure")
        }

        override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T {
            block()
            error("synthetic commit failure")
        }
    }

    @Test
    fun `a ping that fails cooldown never triggers a push`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)
            fx.deviceInstallationRepository.seed(userId = 500, installationId = "device-a")
            fx.ping(buyerUserId = 1, vehicleId = 10).fold(onSuccess = {}, onError = { fail("$it") })
            fx.pushSender.sent.clear()

            fx.ping(buyerUserId = 1, vehicleId = 10) // within cooldown, rejected

            assertTrue(fx.pushSender.sent.isEmpty())
        }
    }

    @Test
    fun `a vendor with no registered device installations is simply not pushed to`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)

            val result = fx.ping(buyerUserId = 1, vehicleId = 10)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertTrue(fx.pushSender.sent.isEmpty())
        }
    }

    @Test
    fun `a stale device installation that FCM rejects as invalid is deleted, and the ping still succeeds`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)
            fx.deviceInstallationRepository.seed(userId = 500, installationId = "stale-device")
            fx.pushSender.failNextSendTo("stale-device", InvalidPushTargetException("target gone"))

            val result = fx.ping(buyerUserId = 1, vehicleId = 10)

            result.fold(onSuccess = {}, onError = { fail("a push failure must never fail the ping: $it") })
            assertTrue(
                fx.deviceInstallationRepository.findAllForUser(500).isEmpty(),
                "stale installation should self-heal out",
            )
        }
    }

    @Test
    fun `a non-invalid-target push failure does not delete the installation, and the ping still succeeds`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)
            fx.deviceInstallationRepository.seed(userId = 500, installationId = "device-a")
            fx.pushSender.failNextSendTo(
                "device-a",
                PermanentPushDeliveryException("fcm rejected the request shape"),
            )

            val result = fx.ping(buyerUserId = 1, vehicleId = 10)

            result.fold(onSuccess = {}, onError = { fail("a push failure must never fail the ping: $it") })
            assertEquals(
                1,
                fx.deviceInstallationRepository.findAllForUser(500).size,
                "only invalid targets self-heal, not any failure",
            )
        }
    }

    @Test
    fun `two different exact coordinates in the same H3 cell produce the identical coarsened point`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)
            val cellOfBuyerOne = fx.cellIndexer.cellFor(BUYER_LATITUDE, BUYER_LONGITUDE)
            val center = fx.cellIndexer.centerOf(cellOfBuyerOne)
            // Precondition, not an assumption: the cell's own center must map back to the same
            // cell, otherwise this pair of coordinates wouldn't actually exercise "two different
            // inputs, one cell" and the test below would need a different second point.
            assertEquals(cellOfBuyerOne, fx.cellIndexer.cellFor(center.latitude, center.longitude))

            fx
                .ping(buyerUserId = 1, vehicleId = 10, latitude = BUYER_LATITUDE, longitude = BUYER_LONGITUDE)
                .fold(onSuccess = {}, onError = { fail("$it") })
            fx
                .ping(buyerUserId = 2, vehicleId = 10, latitude = center.latitude, longitude = center.longitude)
                .fold(onSuccess = {}, onError = { fail("$it") })

            val (_, firstNotification) = fx.hub.publishedTo[0]
            val (_, secondNotification) = fx.hub.publishedTo[1]
            assertEquals(firstNotification.latitude, secondNotification.latitude)
            assertEquals(firstNotification.longitude, secondNotification.longitude)
        }
    }

    @Test
    fun `the exact coordinate the buyer sent never reaches the driver's notification or push`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)
            fx.deviceInstallationRepository.seed(userId = 500, installationId = "device-a")

            fx
                .ping(buyerUserId = 1, vehicleId = 10, latitude = BUYER_LATITUDE, longitude = BUYER_LONGITUDE)
                .fold(onSuccess = {}, onError = { fail("$it") })

            val (_, notification) = fx.hub.publishedTo.single()
            assertNotEquals(BUYER_LATITUDE, notification.latitude)
            assertNotEquals(BUYER_LONGITUDE, notification.longitude)

            val push = fx.pushSender.sent.single()
            assertNotEquals(BUYER_LATITUDE.toString(), push.data[PUSH_DATA_KEY_LATITUDE])
            assertNotEquals(BUYER_LONGITUDE.toString(), push.data[PUSH_DATA_KEY_LONGITUDE])
            assertEquals(notification.latitude.toString(), push.data[PUSH_DATA_KEY_LATITUDE])
            assertEquals(notification.longitude.toString(), push.data[PUSH_DATA_KEY_LONGITUDE])
        }
    }

    @Test
    fun `pinging a vehicle whose active shift is private returns VEHICLE_NOT_FOUND`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(
                vehicleId = 10,
                vendorUserId = 500,
                sharesLocationWithCustomers = false,
            )

            val result =
                fx.ping(buyerUserId = 1, vehicleId = 10, latitude = BUYER_LATITUDE, longitude = BUYER_LONGITUDE)

            result.fold(
                onSuccess = { fail("private shift must not reveal active status") },
                onError = { assertEquals(PingError.VEHICLE_NOT_FOUND, it) },
            )
            assertTrue(fx.hub.publishedTo.isEmpty())
            assertTrue(fx.pushSender.sent.isEmpty())
        }
    }

    @Test
    fun `more than 10 inbound pings per 5 minutes from distinct buyers hits COOLDOWN_ACTIVE`() {
        runBlocking {
            val fixedNow = Instant.parse("2026-06-01T12:00:00Z")
            val fx = Fixture(clock = Clock.fixed(fixedNow, ZoneOffset.UTC))
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500, sharesLocationWithCustomers = true)

            (1L..MAX_INBOUND_PINGS_PER_VEHICLE_WINDOW).forEach { buyerId ->
                fx
                    .ping(buyerUserId = buyerId, vehicleId = 10, latitude = BUYER_LATITUDE, longitude = BUYER_LONGITUDE)
                    .fold(onSuccess = {}, onError = { fail("buyer $buyerId expected success, got $it") })
            }

            val eleventh =
                fx.ping(buyerUserId = 999L, vehicleId = 10, latitude = BUYER_LATITUDE, longitude = BUYER_LONGITUDE)

            eleventh.fold(
                onSuccess = { fail("11th distinct buyer within 5m should hit COOLDOWN_ACTIVE") },
                onError = { assertEquals(PingError.COOLDOWN_ACTIVE, it) },
            )
            assertEquals(MAX_INBOUND_PINGS_PER_VEHICLE_WINDOW.toInt(), fx.hub.publishedTo.size)
        }
    }

    @Test
    fun `pinging with a live location hub rejects missing or distant vehicles and allows nearby ones`() {
        runBlocking {
            val locationHub = InMemoryVehicleLocationHub(H3CellIndexer())
            val fx = Fixture(vehicleLocationHub = locationHub)
            fx.vehicleRepository.seed(10)
            fx.assignmentService.seedActive(
                vehicleId = 10,
                vendorUserId = 500,
                sharesLocationWithCustomers = true,
            )
            val assignmentId = 10L

            // Missing live fix in hub -> VEHICLE_NOT_FOUND
            fx.ping(buyerUserId = 1, vehicleId = 10, latitude = BUYER_LATITUDE, longitude = BUYER_LONGITUDE).fold(
                onSuccess = { fail("expected VEHICLE_NOT_FOUND when hub has no live fix") },
                onError = { assertEquals(PingError.VEHICLE_NOT_FOUND, it) },
            )

            // Distant live fix (~200 km away) -> VEHICLE_NOT_FOUND
            val now = Instant.now()
            locationHub.publish(
                VehicleLocationUpdate(
                    vehicleId = 10,
                    vendorUserId = 500,
                    latitude = 46.2530,
                    longitude = 20.1414,
                    recordedAt = now,
                    receivedAt = now,
                    cellId = CellId(H3CellIndexer().cellFor(46.2530, 20.1414).value),
                    sharesLocationWithCustomers = true,
                    assignmentId = assignmentId,
                    locationSequence = 1,
                ),
            )
            fx.ping(buyerUserId = 1, vehicleId = 10, latitude = BUYER_LATITUDE, longitude = BUYER_LONGITUDE).fold(
                onSuccess = { fail("expected VEHICLE_NOT_FOUND when vehicle is beyond MAX_PING_DISTANCE_KM") },
                onError = { assertEquals(PingError.VEHICLE_NOT_FOUND, it) },
            )

            // Nearby live fix -> succeeds
            locationHub.publish(
                VehicleLocationUpdate(
                    vehicleId = 10,
                    vendorUserId = 500,
                    latitude = BUYER_LATITUDE,
                    longitude = BUYER_LONGITUDE,
                    recordedAt = now.plusSeconds(1),
                    receivedAt = now.plusSeconds(1),
                    cellId = CellId(H3CellIndexer().cellFor(BUYER_LATITUDE, BUYER_LONGITUDE).value),
                    sharesLocationWithCustomers = true,
                    assignmentId = assignmentId,
                    locationSequence = 2,
                ),
            )
            fx.ping(buyerUserId = 1, vehicleId = 10, latitude = BUYER_LATITUDE, longitude = BUYER_LONGITUDE).fold(
                onSuccess = {},
                onError = { fail("expected nearby live vehicle ping to succeed but got $it") },
            )
        }
    }

    @Test
    fun `pinging a quarantined vehicle or an Art 18 restricted driver is rejected as VEHICLE_NOT_FOUND`() {
        runBlocking {
            val fx = Fixture()
            fx.vehicleRepository.seedQuarantined(10)
            fx.assignmentService.seedActive(vehicleId = 10, vendorUserId = 500)

            fx.ping(buyerUserId = 1, vehicleId = 10).fold(
                onSuccess = { fail("expected VEHICLE_NOT_FOUND for quarantined vehicle") },
                onError = { assertEquals(PingError.VEHICLE_NOT_FOUND, it) },
            )

            fx.vehicleRepository.seed(11)
            fx.assignmentService.seedActive(vehicleId = 11, vendorUserId = 501)
            fx.restrictedUserIds += 501L

            fx.ping(buyerUserId = 1, vehicleId = 11).fold(
                onSuccess = { fail("expected VEHICLE_NOT_FOUND for Art. 18 restricted driver") },
                onError = { assertEquals(PingError.VEHICLE_NOT_FOUND, it) },
            )
        }
    }
}
