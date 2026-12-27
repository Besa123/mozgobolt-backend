/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.service

import com.mozgobolt.core.data.push.FakePushNotificationSender
import com.mozgobolt.core.data.push.InvalidPushTargetException
import com.mozgobolt.core.data.push.PermanentPushDeliveryException
import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionSavepointFailure
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_COMPANY_ID
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_SAVED_LOCATION_ID
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_TYPE
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_VEHICLE_ID
import com.mozgobolt.core.domain.push.PushEventType
import com.mozgobolt.feature.companyFavorite.domain.CompanyFavoriteRepository
import com.mozgobolt.feature.compliance.domain.UserRestrictionChecker
import com.mozgobolt.feature.deviceInstallation.domain.FakeDeviceInstallationRepository
import com.mozgobolt.feature.deviceInstallation.service.DeviceInstallationServiceI
import com.mozgobolt.feature.proximityNotification.domain.ProximityAlertCandidateRepository
import com.mozgobolt.feature.proximityNotification.domain.ProximityChunkSequenceFence
import com.mozgobolt.feature.proximityNotification.domain.ProximityNotificationClaimResult
import com.mozgobolt.feature.proximityNotification.domain.ProximityNotificationRepository
import com.mozgobolt.feature.proximityNotification.domain.ProximityPointSequenceFence
import com.mozgobolt.feature.proximityNotification.domain.ProximitySequenceFence
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertBatch
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertPoint
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityNotificationCandidate
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityNotificationRecord
import com.mozgobolt.feature.savedLocation.domain.SavedLocationRepository
import com.mozgobolt.feature.savedLocation.domain.model.UserSavedLocation
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import com.mozgobolt.feature.vehicleTracking.domain.NoOpVehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.haversineKm
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import com.mozgobolt.feature.vehicleTracking.service.MicrometerVehicleTrackingMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.toJavaDuration

class ProximityAlertServiceITest {
    // Budapest, roughly — the exact coordinates don't matter, only the relative distances below.
    private val savedPoint = 47.4979 to 19.0402

    // A few dozen meters from savedPoint — well within any radiusKm used in this file.
    private val insidePoint = 47.4980 to 19.0403

    // Tens of km away — well outside any radiusKm used in this file.
    private val outsidePoint = 47.6000 to 19.4000

    private class FakeCompanyFavoriteRepository : CompanyFavoriteRepository {
        private val favoritingUserIdsByCompany = mutableMapOf<Long, MutableSet<Long>>()

        var findUserIdsFavoritingCompanyCallCount = 0
            private set

        fun seedFavorite(
            companyId: Long,
            userId: Long,
        ) {
            favoritingUserIdsByCompany.getOrPut(companyId) { mutableSetOf() }.add(userId)
        }

        fun currentFavoritingUserIds(companyId: Long): Set<Long> =
            favoritingUserIdsByCompany[companyId]?.toSet() ?: emptySet()

        override suspend fun addIfAbsent(
            userId: Long,
            companyId: Long,
        ) = error("not exercised by this test")

        override suspend fun remove(
            userId: Long,
            companyId: Long,
        ): Boolean = favoritingUserIdsByCompany[companyId]?.remove(userId) == true

        override suspend fun findAllForUser(userId: Long) = error("not exercised by this test")

        override suspend fun findPageForUser(
            userId: Long,
            limit: Int,
            cursor: IdKeysetCursor?,
        ) = error("not exercised by this test")

        override suspend fun findUserIdsFavoritingCompany(companyId: Long): List<Long> {
            findUserIdsFavoritingCompanyCallCount++
            return favoritingUserIdsByCompany[companyId]?.toList() ?: emptyList()
        }
    }

    private class FakeSavedLocationRepository : SavedLocationRepository {
        private val locationsById = mutableMapOf<Long, UserSavedLocation>()
        private var nextId = 1L

        var findAllForUsersCallCount = 0
            private set

        override suspend fun countForUserForUpdate(userId: Long): Long =
            locationsById.values.count { it.userId == userId }.toLong()

        fun seed(
            userId: Long,
            label: String,
            latitude: Double,
            longitude: Double,
            radiusKm: Double,
        ): UserSavedLocation {
            val location =
                UserSavedLocation(
                    id = nextId++,
                    userId = userId,
                    label = label,
                    latitude = latitude,
                    longitude = longitude,
                    radiusKm = radiusKm,
                    createdAt = Instant.now(),
                )
            locationsById[location.id] = location
            return location
        }

        override suspend fun create(
            userId: Long,
            label: String,
            latitude: Double,
            longitude: Double,
            radiusKm: Double,
        ) = error("not exercised by this test")

        override suspend fun findById(id: Long) = error("not exercised by this test")

        override suspend fun findAllForUser(userId: Long) = error("not exercised by this test")

        override suspend fun findPageForUser(
            userId: Long,
            limit: Int,
            cursor: IdKeysetCursor?,
        ) = error("not exercised by this test")

        override suspend fun delete(id: Long) = error("not exercised by this test")

        override suspend fun findAllForUsers(userIds: Collection<Long>): List<UserSavedLocation> {
            findAllForUsersCallCount++
            if (userIds.isEmpty()) return emptyList()
            return locationsById.values.filter { it.userId in userIds }
        }
    }

    private class FakeProximityAlertCandidateRepository(
        private val favoriteRepository: FakeCompanyFavoriteRepository,
        private val savedLocationRepository: FakeSavedLocationRepository,
    ) : ProximityAlertCandidateRepository {
        var findSavedLocationsForCompanyCallCount = 0
            private set
        var lockCurrentSavedLocationIdsForCompanyCallCount = 0
            private set
        var failNextFindSavedLocationsForCompany = false
        var removeFavoriteAfterNextLookup = false
        private val candidateUserIdByLocationId = mutableMapOf<Long, Long>()

        override suspend fun findSavedLocationsForCompany(companyId: Long): List<UserSavedLocation> {
            findSavedLocationsForCompanyCallCount++
            if (failNextFindSavedLocationsForCompany) {
                failNextFindSavedLocationsForCompany = false
                error("simulated candidate lookup failure")
            }
            val favoritingUserIds = favoriteRepository.findUserIdsFavoritingCompany(companyId)
            if (favoritingUserIds.isEmpty()) return emptyList()
            val candidates = savedLocationRepository.findAllForUsers(favoritingUserIds)
            candidates.forEach { candidate -> candidateUserIdByLocationId[candidate.id] = candidate.userId }
            if (removeFavoriteAfterNextLookup) {
                removeFavoriteAfterNextLookup = false
                favoriteRepository.remove(userId = favoritingUserIds.first(), companyId = companyId)
            }
            return candidates
        }

        override suspend fun lockCurrentSavedLocationIdsForCompany(
            companyId: Long,
            candidateIds: Set<Long>,
        ): Set<Long> {
            lockCurrentSavedLocationIdsForCompanyCallCount++
            val currentFavoriteUserIds = favoriteRepository.currentFavoritingUserIds(companyId)
            return candidateIds.filterTo(HashSet()) { candidateId ->
                candidateUserIdByLocationId[candidateId]?.let(currentFavoriteUserIds::contains) == true
            }
        }
    }

    /** In-memory equivalent of the repository's atomic notification claim. */
    private class FakeProximityNotificationRepository : ProximityNotificationRepository {
        private val records = mutableMapOf<Triple<Long, Long, Long>, ProximityNotificationRecord>()
        private val latestReservedSequenceByAssignment = mutableMapOf<Long, Long>()
        private val lastProcessedSequenceByAssignment = mutableMapOf<Long, Long>()
        private var nextId = 1L
        private var activeTransactionIdentity: Any? = null

        var recordWriteCount = 0
            private set

        var markOutsideCallCount = 0
            private set

        var claimEntryNotificationsCallCount = 0
            private set
        var sequenceFenceAcquisitionCount = 0
            private set
        var sequenceFencePersistenceCount = 0
            private set

        var failNextClaimEntryNotifications = false
        var failNextMarkOutside = false
        var failNextChunkFencePersistence = false

        override suspend fun currentDatabaseTime(): Instant = Instant.now()

        override suspend fun find(
            buyerUserId: Long,
            savedLocationId: Long,
            vehicleId: Long,
        ): ProximityNotificationRecord? = records[Triple(buyerUserId, savedLocationId, vehicleId)]

        override suspend fun recordEntryAttempted(
            buyerUserId: Long,
            savedLocationId: Long,
            vehicleId: Long,
            attemptedAt: Instant,
        ): ProximityNotificationRecord {
            recordWriteCount++
            val key = Triple(buyerUserId, savedLocationId, vehicleId)
            val existing = records[key]
            val record =
                ProximityNotificationRecord(
                    id = existing?.id ?: nextId++,
                    buyerUserId = buyerUserId,
                    savedLocationId = savedLocationId,
                    vehicleId = vehicleId,
                    currentlyInside = true,
                    lastAttemptedAt = attemptedAt,
                )
            records[key] = record
            return record
        }

        private suspend fun claimEntryNotification(
            buyerUserId: Long,
            savedLocationId: Long,
            vehicleId: Long,
            attemptedAt: Instant,
            cooldownCutoff: Instant,
        ): Boolean {
            val existing = find(buyerUserId, savedLocationId, vehicleId)
            val shouldSuppress =
                existing?.let {
                    it.currentlyInside && it.lastAttemptedAt.isAfter(cooldownCutoff)
                } == true
            if (shouldSuppress) return false

            recordEntryAttempted(buyerUserId, savedLocationId, vehicleId, attemptedAt)
            return true
        }

        override suspend fun claimEntryNotifications(
            batch: ProximityAlertBatch,
            point: ProximityAlertPoint,
            candidates: List<ProximityNotificationCandidate>,
            attemptedAt: Instant,
            cooldownCutoff: Instant,
            sequenceFence: ProximitySequenceFence?,
        ): ProximityNotificationClaimResult {
            if (candidates.isEmpty()) return ProximityNotificationClaimResult.NoCandidates
            claimEntryNotificationsCallCount++
            if (failNextClaimEntryNotifications) {
                failNextClaimEntryNotifications = false
                error("simulated claim failure")
            }
            if (reserveSequenceFence(batch, point, sequenceFence) is SequenceFenceReservation.Stale) {
                return ProximityNotificationClaimResult.Stale
            }

            val recentLocationsByBuyer =
                records.values
                    .filter { record ->
                        record.vehicleId == batch.vehicleId && record.lastAttemptedAt.isAfter(cooldownCutoff)
                    }.groupBy(
                        keySelector = ProximityNotificationRecord::buyerUserId,
                        valueTransform = ProximityNotificationRecord::savedLocationId,
                    ).mapValues { (_, ids) -> ids.toSet() }
            val eligibleCandidates =
                candidates
                    .sortedBy(ProximityNotificationCandidate::savedLocationId)
                    .filter { candidate ->
                        recentLocationsByBuyer[candidate.buyerUserId]
                            .orEmpty()
                            .all { it == candidate.savedLocationId }
                    }.distinctBy(ProximityNotificationCandidate::buyerUserId)
            val claimedLocationIds =
                eligibleCandidates.mapNotNull { candidate ->
                    candidate.savedLocationId.takeIf {
                        claimEntryNotification(
                            candidate.buyerUserId,
                            candidate.savedLocationId,
                            batch.vehicleId,
                            attemptedAt,
                            cooldownCutoff,
                        )
                    }
                }
            return ProximityNotificationClaimResult.Processed(claimedLocationIds.toSet())
        }

        override suspend fun createChunkSequenceFence(
            batch: ProximityAlertBatch,
            points: List<ProximityAlertPoint>,
        ): ProximityChunkSequenceFence {
            val transactionIdentity = Any()
            activeTransactionIdentity = transactionIdentity
            return ProximityChunkSequenceFence(batch, points, transactionIdentity)
        }

        override suspend fun persistChunkSequenceFence(
            batch: ProximityAlertBatch,
            sequenceFence: ProximityChunkSequenceFence,
        ): Boolean {
            sequenceFencePersistenceCount++
            if (failNextChunkFencePersistence) {
                failNextChunkFencePersistence = false
                return false
            }

            val transactionIdentity = activeTransactionIdentity
            val update = sequenceFence.pendingSequenceUpdate()
            val latestReservedSequence =
                latestReservedSequenceByAssignment[batch.assignmentId] ?: batch.latestReservedLocationSequence
            val lastProcessedSequence = lastProcessedSequenceByAssignment[batch.assignmentId] ?: 0L
            val sequenceAccepted =
                transactionIdentity != null &&
                    sequenceFence.matches(batch, transactionIdentity) &&
                    latestReservedSequence >= batch.latestReservedLocationSequence &&
                    (update == null || lastProcessedSequence == update.expectedSequence)
            if (sequenceAccepted && update != null) {
                lastProcessedSequenceByAssignment[batch.assignmentId] = update.highestSuccessfulSequence
            }
            return sequenceAccepted
        }

        override suspend fun markOutside(
            batch: ProximityAlertBatch,
            point: ProximityAlertPoint,
            savedLocationIds: Collection<Long>,
            sequenceFence: ProximitySequenceFence?,
        ): ProximitySequenceFence? {
            if (savedLocationIds.isEmpty()) return null
            markOutsideCallCount++
            if (failNextMarkOutside) {
                failNextMarkOutside = false
                error("simulated outside-write failure")
            }
            val acceptedFence =
                when (val reservation = reserveSequenceFence(batch, point, sequenceFence)) {
                    is SequenceFenceReservation.Accepted -> reservation.sequenceFence
                    SequenceFenceReservation.Stale -> return null
                }

            records.entries
                .filter { (key, record) ->
                    key.third == batch.vehicleId && key.second in savedLocationIds &&
                        record.currentlyInside
                }.forEach { (key, record) -> records[key] = record.copy(currentlyInside = false) }
            return acceptedFence
        }

        private sealed interface SequenceFenceReservation {
            data class Accepted(
                val sequenceFence: ProximitySequenceFence,
            ) : SequenceFenceReservation

            data object Stale : SequenceFenceReservation
        }

        private fun reserveSequenceFence(
            batch: ProximityAlertBatch,
            point: ProximityAlertPoint,
            sequenceFence: ProximitySequenceFence?,
        ): SequenceFenceReservation {
            val transactionIdentity = activeTransactionIdentity ?: return SequenceFenceReservation.Stale
            val chunkFence =
                (sequenceFence as? ProximityChunkSequenceFence)
                    ?.takeIf { it.matches(batch, transactionIdentity) }
            val pointFence =
                (sequenceFence as? ProximityPointSequenceFence)
                    ?.takeIf { it.matches(batch, point, transactionIdentity) }
            return when {
                chunkFence != null -> {
                    val canAdvance =
                        chunkFence.canProcess(point) &&
                            (!chunkFence.isInitialSequenceFenceRequired || advanceSequenceIfCurrent(batch, point))
                    if (canAdvance) {
                        SequenceFenceReservation.Accepted(chunkFence)
                    } else {
                        SequenceFenceReservation.Stale
                    }
                }

                pointFence != null -> {
                    SequenceFenceReservation.Accepted(pointFence)
                }

                advanceSequenceIfCurrent(batch, point) -> {
                    SequenceFenceReservation.Accepted(ProximityPointSequenceFence(batch, point, transactionIdentity))
                }

                else -> {
                    SequenceFenceReservation.Stale
                }
            }
        }

        private fun advanceSequenceIfCurrent(
            batch: ProximityAlertBatch,
            point: ProximityAlertPoint,
        ): Boolean {
            sequenceFenceAcquisitionCount++
            val latestReservedSequence =
                maxOf(
                    latestReservedSequenceByAssignment[batch.assignmentId] ?: 0L,
                    batch.latestReservedLocationSequence,
                )
            latestReservedSequenceByAssignment[batch.assignmentId] = latestReservedSequence
            if (latestReservedSequence < batch.latestReservedLocationSequence) return false

            val lastProcessedSequence = lastProcessedSequenceByAssignment[batch.assignmentId] ?: 0L
            if (point.locationSequence < lastProcessedSequence) return false
            lastProcessedSequenceByAssignment[batch.assignmentId] =
                maxOf(lastProcessedSequence, point.locationSequence)
            return true
        }

        override suspend fun deleteForUserAndCompany(
            buyerUserId: Long,
            companyId: Long,
        ): Int = error("not exercised by this test")
    }

    private class CountingTransactionalRunner(
        private val savepointFailure: Throwable? = null,
    ) : TransactionalRunner {
        private val delegate = NoopTransactionalRunner()
        var transactionCount = 0
            private set
        var savepointCount = 0
            private set
        var rollbackCount = 0
            private set

        override suspend fun <T> transactional(block: suspend () -> T): T {
            transactionCount++
            return delegate.transactional(block)
        }

        override suspend fun <T> savepoint(block: suspend () -> T): T {
            savepointCount++
            savepointFailure?.let { throw it }
            return delegate.savepoint(block)
        }

        override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T {
            transactionCount++
            return when (val outcome = block()) {
                is TransactionOutcome.Commit -> {
                    outcome.value
                }

                is TransactionOutcome.Rollback -> {
                    rollbackCount++
                    outcome.value
                }
            }
        }
    }

    private class FailingBatchCommitTransactionalRunner : TransactionalRunner {
        private val delegate = NoopTransactionalRunner()
        var transactionCount = 0
            private set

        override suspend fun <T> transactional(block: suspend () -> T): T {
            transactionCount++
            val result = delegate.transactional(block)
            if (transactionCount == 2) error("simulated state batch commit failure")
            return result
        }

        override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T {
            transactionCount++
            val result = delegate.transactionalWithOutcome(block)
            if (transactionCount == 2) error("simulated state batch commit failure")
            return result
        }
    }

    private class Fixture(
        transactionRunner: TransactionalRunner = NoopTransactionalRunner(),
        metrics: VehicleTrackingMetrics = NoOpVehicleTrackingMetrics,
        userRestrictionChecker: UserRestrictionChecker = UserRestrictionChecker { false },
    ) {
        private val vehicleId = 100L
        private val assignmentId = 200L
        private var nextLocationSequence = 1L

        val favoriteRepository = FakeCompanyFavoriteRepository()
        val savedLocationRepository = FakeSavedLocationRepository()
        val candidateRepository =
            FakeProximityAlertCandidateRepository(favoriteRepository, savedLocationRepository)
        val proximityNotificationRepository = FakeProximityNotificationRepository()
        val deviceInstallationRepository = FakeDeviceInstallationRepository()
        val pushSender = FakePushNotificationSender()
        val deviceInstallationService =
            DeviceInstallationServiceI(deviceInstallationRepository, NoopTransactionalRunner(), pushSender)
        val service =
            ProximityAlertServiceI(
                candidateRepository = candidateRepository,
                proximityNotificationRepository = proximityNotificationRepository,
                deviceInstallationService = deviceInstallationService,
                tx = transactionRunner,
                metrics = metrics,
                userRestrictionChecker = userRestrictionChecker,
            )

        suspend fun evaluate(
            latitude: Double,
            longitude: Double,
        ) {
            evaluateBatch(listOf(GeoPoint(latitude, longitude)))
        }

        suspend fun evaluateBatch(points: List<GeoPoint>) {
            if (points.isEmpty()) return

            val sequencedPoints =
                points.map { point ->
                    ProximityAlertPoint(
                        locationSequence = nextLocationSequence++,
                        geoPoint = point,
                    )
                }
            service.evaluateBatch(
                ProximityAlertBatch(
                    vehicleId = vehicleId,
                    assignmentId = assignmentId,
                    companyId = 1,
                    latestReservedLocationSequence = sequencedPoints.last().locationSequence,
                    points = sequencedPoints,
                ),
            )
        }
    }

    @Test
    fun `proximity alert points and batches enforce their sequence contract without exposing coordinates`() {
        val location = GeoPoint(insidePoint.first, insidePoint.second)
        val point = ProximityAlertPoint(locationSequence = 1, geoPoint = location)
        val batch =
            ProximityAlertBatch(
                vehicleId = 100,
                assignmentId = 200,
                companyId = 1,
                latestReservedLocationSequence = 1,
                points = listOf(point),
            )

        assertEquals(1, batch.points.single().locationSequence)
        assertFalse(point.toString().contains(insidePoint.first.toString()))
        assertFailsWith<IllegalArgumentException> { ProximityAlertPoint(locationSequence = 0, geoPoint = location) }
        assertFailsWith<IllegalArgumentException> {
            ProximityAlertBatch(
                vehicleId = 100,
                assignmentId = 200,
                companyId = 1,
                latestReservedLocationSequence = 1,
                points = listOf(ProximityAlertPoint(locationSequence = 2, geoPoint = location)),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            ProximityAlertBatch(
                vehicleId = 100,
                assignmentId = 200,
                companyId = 1,
                latestReservedLocationSequence = 2,
                points =
                    listOf(
                        ProximityAlertPoint(locationSequence = 2, geoPoint = location),
                        ProximityAlertPoint(locationSequence = 1, geoPoint = location),
                    ),
            )
        }
    }

    @Test
    fun `a vehicle entering a favoriting buyer's saved-location radius sends exactly one push`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val (savedLat, savedLon) = savedPoint
            val savedLocation =
                fx.savedLocationRepository.seed(
                    userId = 10,
                    label = "Home",
                    latitude = savedLat,
                    longitude = savedLon,
                    radiusKm = 1.0,
                )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")
            val (insideLat, insideLon) = insidePoint

            fx.evaluate(latitude = insideLat, longitude = insideLon)

            assertEquals(1, fx.pushSender.sent.size)
            val sentPush = fx.pushSender.sent.single()
            assertEquals("buyer-device", sentPush.installationId)
            assertEquals(
                mapOf(
                    PUSH_DATA_KEY_TYPE to PushEventType.PROXIMITY_ALERT.name,
                    PUSH_DATA_KEY_COMPANY_ID to "1",
                    PUSH_DATA_KEY_VEHICLE_ID to "100",
                    PUSH_DATA_KEY_SAVED_LOCATION_ID to savedLocation.id.toString(),
                ),
                sentPush.data,
            )
            assertFalse("savedLocationLabel" in sentPush.data)
            assertFalse("Home" in sentPush.data.values)
        }
    }

    @Test
    fun `a delayed older outside point cannot reset a later inside state`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val (savedLat, savedLon) = savedPoint
            val savedLocation =
                fx.savedLocationRepository.seed(
                    userId = 10,
                    label = "Home",
                    latitude = savedLat,
                    longitude = savedLon,
                    radiusKm = 1.0,
                )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")
            val latestInsidePoint =
                ProximityAlertPoint(
                    locationSequence = 2,
                    geoPoint = GeoPoint(insidePoint.first, insidePoint.second),
                )
            val latestBatch =
                ProximityAlertBatch(
                    vehicleId = 100,
                    assignmentId = 200,
                    companyId = 1,
                    latestReservedLocationSequence = 2,
                    points = listOf(latestInsidePoint),
                )
            val olderOutsidePoint =
                ProximityAlertPoint(
                    locationSequence = 1,
                    geoPoint = GeoPoint(outsidePoint.first, outsidePoint.second),
                )
            val olderBatch =
                ProximityAlertBatch(
                    vehicleId = 100,
                    assignmentId = 200,
                    companyId = 1,
                    latestReservedLocationSequence = 1,
                    points = listOf(olderOutsidePoint),
                )

            fx.service.evaluateBatch(latestBatch)
            fx.service.evaluateBatch(olderBatch)

            assertEquals(1, fx.pushSender.sent.size)
            val record = assertNotNull(fx.proximityNotificationRepository.find(10, savedLocation.id, 100))
            assertTrue(record.currentlyInside)
        }
    }

    @Test
    fun `candidate lookups share one transaction`() {
        runBlocking {
            val tx = CountingTransactionalRunner()
            val fx = Fixture(tx)
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)

            fx.evaluateBatch(listOf(GeoPoint(savedPoint.first, savedPoint.second)))

            assertEquals(1, fx.candidateRepository.findSavedLocationsForCompanyCallCount)
            assertEquals(1, tx.transactionCount)
            assertEquals(1, fx.favoriteRepository.findUserIdsFavoritingCompanyCallCount)
            assertEquals(1, fx.savedLocationRepository.findAllForUsersCallCount)
        }
    }

    @Test
    fun `candidate lookup failure prevents state operations`() {
        runBlocking {
            val tx = CountingTransactionalRunner()
            val fx = Fixture(tx)
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedPoint.first,
                longitude = savedPoint.second,
                radiusKm = 1.0,
            )
            fx.candidateRepository.failNextFindSavedLocationsForCompany = true

            fx.evaluate(insidePoint.first, insidePoint.second)

            assertEquals(1, fx.candidateRepository.findSavedLocationsForCompanyCallCount)
            assertEquals(1, tx.transactionCount)
            assertEquals(0, fx.proximityNotificationRepository.markOutsideCallCount)
            assertEquals(0, fx.proximityNotificationRepository.claimEntryNotificationsCallCount)
            assertTrue(fx.pushSender.sent.isEmpty())
        }
    }

    @Test
    fun `a favorite removed after candidate lookup cannot recreate proximity state`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val savedLocation =
                fx.savedLocationRepository.seed(
                    userId = 10,
                    label = "Home",
                    latitude = savedPoint.first,
                    longitude = savedPoint.second,
                    radiusKm = 1.0,
                )
            fx.candidateRepository.removeFavoriteAfterNextLookup = true

            fx.evaluate(insidePoint.first, insidePoint.second)

            assertEquals(1, fx.candidateRepository.findSavedLocationsForCompanyCallCount)
            assertEquals(1, fx.candidateRepository.lockCurrentSavedLocationIdsForCompanyCallCount)
            assertEquals(0, fx.proximityNotificationRepository.claimEntryNotificationsCallCount)
            assertNull(fx.proximityNotificationRepository.find(10, savedLocation.id, 100))
            assertTrue(fx.pushSender.sent.isEmpty())
        }
    }

    @Test
    fun `proximity metrics separate lookup partition state and notification work`() {
        runBlocking {
            val registry = SimpleMeterRegistry()
            val fx = Fixture(metrics = MicrometerVehicleTrackingMetrics(registry))
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedPoint.first,
                longitude = savedPoint.second,
                radiusKm = 1.0,
            )

            fx.evaluate(savedPoint.first, savedPoint.second)

            listOf(
                "candidate_lookup",
                "candidate_partition",
                "state_chunk",
                "notification_dispatch",
            ).forEach { phase ->
                assertEquals(
                    if (phase == "candidate_lookup") 2 else 1,
                    registry
                        .get("mozgobolt.vehicle_tracking.telemetry.proximity_alert.$phase")
                        .timer()
                        .count(),
                    "$phase should be measured once",
                )
            }
        }
    }

    @Test
    fun `inside candidates share one savepoint-isolated claim per point`() {
        runBlocking {
            val tx = CountingTransactionalRunner()
            val fx = Fixture(tx)
            val candidateCount = 25
            repeat(candidateCount) { index ->
                val userId = index.toLong()
                fx.favoriteRepository.seedFavorite(companyId = 1, userId = userId)
                fx.savedLocationRepository.seed(
                    userId = userId,
                    label = "Location $userId",
                    latitude = savedPoint.first,
                    longitude = savedPoint.second,
                    radiusKm = 1.0,
                )
            }

            fx.evaluateBatch(listOf(GeoPoint(insidePoint.first, insidePoint.second)))

            assertEquals(1, fx.candidateRepository.findSavedLocationsForCompanyCallCount)
            assertEquals(1, fx.proximityNotificationRepository.claimEntryNotificationsCallCount)
            assertEquals(2, tx.transactionCount)
            assertEquals(1, tx.savepointCount)
            assertEquals(candidateCount, fx.proximityNotificationRepository.recordWriteCount)
        }
    }

    @Test
    fun `inside and outside writes reuse one sequence fence for the same point`() {
        runBlocking {
            val tx = CountingTransactionalRunner()
            val fx = Fixture(tx)
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedPoint.first,
                longitude = savedPoint.second,
                radiusKm = 1.0,
            )
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Work",
                latitude = outsidePoint.first,
                longitude = outsidePoint.second,
                radiusKm = 1.0,
            )

            fx.evaluate(insidePoint.first, insidePoint.second)

            assertEquals(1, fx.proximityNotificationRepository.markOutsideCallCount)
            assertEquals(1, fx.proximityNotificationRepository.claimEntryNotificationsCallCount)
            assertEquals(1, fx.proximityNotificationRepository.sequenceFenceAcquisitionCount)
            assertEquals(2, tx.savepointCount)
        }
    }

    @Test
    fun `state transactions stop at the point chunk boundary`() {
        runBlocking {
            listOf(
                PROXIMITY_POINTS_PER_TRANSACTION to 2,
                PROXIMITY_POINTS_PER_TRANSACTION + 1 to 3,
            ).forEach { (pointCount, expectedTransactionCount) ->
                val tx = CountingTransactionalRunner()
                val fx = Fixture(tx)
                fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
                fx.savedLocationRepository.seed(
                    userId = 10,
                    label = "Home",
                    latitude = savedPoint.first,
                    longitude = savedPoint.second,
                    radiusKm = 1.0,
                )

                fx.evaluateBatch(List(pointCount) { GeoPoint(insidePoint.first, insidePoint.second) })

                assertEquals(1, fx.candidateRepository.findSavedLocationsForCompanyCallCount)
                assertEquals(pointCount, fx.proximityNotificationRepository.claimEntryNotificationsCallCount)
                assertEquals(pointCount, tx.savepointCount)
                assertEquals(expectedTransactionCount, tx.transactionCount)
                assertEquals(
                    expectedTransactionCount - 1,
                    fx.proximityNotificationRepository.sequenceFenceAcquisitionCount,
                )
                assertEquals(
                    expectedTransactionCount - 1,
                    fx.proximityNotificationRepository.sequenceFencePersistenceCount,
                )
            }
        }
    }

    @Test
    fun `failed first outside write does not block an inside claim`() {
        runBlocking {
            val tx = CountingTransactionalRunner()
            val fx = Fixture(tx)
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedPoint.first,
                longitude = savedPoint.second,
                radiusKm = 1.0,
            )
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Work",
                latitude = outsidePoint.first,
                longitude = outsidePoint.second,
                radiusKm = 1.0,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")
            fx.proximityNotificationRepository.failNextMarkOutside = true

            fx.evaluateBatch(listOf(GeoPoint(insidePoint.first, insidePoint.second)))

            assertEquals(1, fx.proximityNotificationRepository.markOutsideCallCount)
            assertEquals(1, fx.proximityNotificationRepository.claimEntryNotificationsCallCount)
            assertEquals(1, fx.pushSender.sent.size)
            assertEquals(2, tx.transactionCount)
            assertEquals(2, tx.savepointCount)
        }
    }

    @Test
    fun `failed first claim does not prevent later points from being evaluated`() {
        runBlocking {
            val tx = CountingTransactionalRunner()
            val fx = Fixture(tx)
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedPoint.first,
                longitude = savedPoint.second,
                radiusKm = 1.0,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")
            fx.proximityNotificationRepository.failNextClaimEntryNotifications = true
            val point = GeoPoint(insidePoint.first, insidePoint.second)

            fx.evaluateBatch(listOf(point, point))

            assertEquals(1, fx.candidateRepository.findSavedLocationsForCompanyCallCount)
            assertEquals(2, fx.proximityNotificationRepository.claimEntryNotificationsCallCount)
            assertEquals(1, fx.pushSender.sent.size)
            assertEquals(2, tx.transactionCount)
            assertEquals(2, tx.savepointCount)
        }
    }

    @Test
    fun `failed outer state transaction never sends claimed pushes`() {
        runBlocking {
            val tx = FailingBatchCommitTransactionalRunner()
            val fx = Fixture(tx)
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedPoint.first,
                longitude = savedPoint.second,
                radiusKm = 1.0,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")

            fx.evaluate(insidePoint.first, insidePoint.second)

            assertEquals(2, tx.transactionCount)
            assertTrue(fx.pushSender.sent.isEmpty())
        }
    }

    @Test
    fun `rejected chunk fence rolls back and never sends claimed pushes`() {
        runBlocking {
            val tx = CountingTransactionalRunner()
            val fx = Fixture(tx)
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedPoint.first,
                longitude = savedPoint.second,
                radiusKm = 1.0,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")
            fx.proximityNotificationRepository.failNextChunkFencePersistence = true

            fx.evaluate(insidePoint.first, insidePoint.second)

            assertEquals(1, fx.proximityNotificationRepository.sequenceFencePersistenceCount)
            assertEquals(1, tx.rollbackCount)
            assertTrue(fx.pushSender.sent.isEmpty())
        }
    }

    @Test
    fun `savepoint setup failure stops later points and sends no pushes`() {
        runBlocking {
            val tx =
                CountingTransactionalRunner(
                    savepointFailure =
                        TransactionSavepointFailure(IllegalStateException("simulated savepoint setup failure")),
                )
            val fx = Fixture(tx)
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedPoint.first,
                longitude = savedPoint.second,
                radiusKm = 1.0,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")

            fx.evaluateBatch(
                List(PROXIMITY_POINTS_PER_TRANSACTION + 1) {
                    GeoPoint(insidePoint.first, insidePoint.second)
                },
            )

            assertEquals(1, fx.candidateRepository.findSavedLocationsForCompanyCallCount)
            assertEquals(1, tx.savepointCount)
            assertEquals(2, tx.transactionCount)
            assertEquals(0, fx.proximityNotificationRepository.claimEntryNotificationsCallCount)
            assertTrue(fx.pushSender.sent.isEmpty())
        }
    }

    @Test
    fun `a buyer who never favorited the vehicle's company is never checked, not even the distance math`() {
        runBlocking {
            val fx = Fixture()
            // No favorite seeded for company 1 at all.
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = 47.4979,
                longitude = 19.0402,
                radiusKm = 1.0,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")
            val (insideLat, insideLon) = insidePoint

            fx.evaluate(latitude = insideLat, longitude = insideLon)

            assertTrue(fx.pushSender.sent.isEmpty())
            assertEquals(
                0,
                fx.savedLocationRepository.findAllForUsersCallCount,
                "no favoriting buyers means the saved-location query, and all distance math, must never even run",
            )
        }
    }

    @Test
    fun `a favoriting buyer with no saved locations is never pushed to`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            // No saved location seeded for user 10.
            val (insideLat, insideLon) = insidePoint

            fx.evaluate(latitude = insideLat, longitude = insideLon)

            assertTrue(fx.pushSender.sent.isEmpty())
        }
    }

    @Test
    fun `a point outside the saved location's radius never sends a push`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val (savedLat, savedLon) = savedPoint
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedLat,
                longitude = savedLon,
                radiusKm = 1.0,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")
            val (outsideLat, outsideLon) = outsidePoint

            fx.evaluate(latitude = outsideLat, longitude = outsideLon)

            assertTrue(fx.pushSender.sent.isEmpty())
        }
    }

    @Test
    fun `a distance exactly equal to the saved location's radius counts as inside`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val (savedLat, savedLon) = savedPoint
            val (pointLat, pointLon) = insidePoint
            // Setting radiusKm to exactly the production Haversine distance between these two
            // points guarantees `distanceKm <= radiusKm` is a true equality, not an approximation
            // — this exercises the "<=" boundary itself, not merely "comfortably under."
            val exactDistanceKm = haversineKm(pointLat, pointLon, savedLat, savedLon)
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedLat,
                longitude = savedLon,
                radiusKm = exactDistanceKm,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")

            fx.evaluate(latitude = pointLat, longitude = pointLon)

            assertEquals(1, fx.pushSender.sent.size, "a point exactly at the radius boundary must count as inside")
        }
    }

    @Test
    fun `a meridian radius boundary remains inside after the latitude prefilter`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val (savedLat, savedLon) = savedPoint
            val pointLat = savedLat + 0.001
            val exactDistanceKm = haversineKm(pointLat, savedLon, savedLat, savedLon)
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedLat,
                longitude = savedLon,
                radiusKm = exactDistanceKm,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")

            fx.evaluate(latitude = pointLat, longitude = savedLon)

            assertEquals(1, fx.pushSender.sent.size, "an exact meridian boundary must pass the conservative filter")
        }
    }

    @Test
    fun `staying inside the radius does not refire before the cooldown elapses`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val (savedLat, savedLon) = savedPoint
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedLat,
                longitude = savedLon,
                radiusKm = 1.0,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")
            val (insideLat, insideLon) = insidePoint
            fx.evaluate(latitude = insideLat, longitude = insideLon)

            fx.evaluate(latitude = insideLat, longitude = insideLon)
            fx.evaluate(latitude = insideLat, longitude = insideLon)

            assertEquals(1, fx.pushSender.sent.size, "still inside, well within the cooldown — must not refire")
        }
    }

    @Test
    fun `leaving and re-entering fires again even within the cooldown window`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val (savedLat, savedLon) = savedPoint
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedLat,
                longitude = savedLon,
                radiusKm = 1.0,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")
            val (insideLat, insideLon) = insidePoint
            val (outsideLat, outsideLon) = outsidePoint
            fx.evaluate(latitude = insideLat, longitude = insideLon)

            fx.evaluate(latitude = outsideLat, longitude = outsideLon)
            fx.evaluate(latitude = insideLat, longitude = insideLon)

            assertEquals(
                2,
                fx.pushSender.sent.size,
                "the re-entry must renotify despite being well within the cooldown",
            )
        }
    }

    @Test
    fun `staying inside long enough for the cooldown to elapse renotifies without ever leaving`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val (savedLat, savedLon) = savedPoint
            val savedLocation =
                fx.savedLocationRepository.seed(
                    userId = 10,
                    label = "Home",
                    latitude = savedLat,
                    longitude = savedLon,
                    radiusKm = 1.0,
                )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")
            // Simulate "already notified a while ago, and still inside" directly, rather than
            // waiting real time in the test.
            val longAgo = Instant.now().minus(PROXIMITY_NOTIFICATION_COOLDOWN.toJavaDuration()).minusSeconds(1)
            fx.proximityNotificationRepository.recordEntryAttempted(10, savedLocation.id, 100, longAgo)
            val (insideLat, insideLon) = insidePoint

            fx.evaluate(latitude = insideLat, longitude = insideLon)

            assertEquals(1, fx.pushSender.sent.size, "cooldown elapsed while continuously inside — should renotify")
        }
    }

    @Test
    fun `staying inside just before the cooldown elapses does not renotify`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val (savedLat, savedLon) = savedPoint
            val savedLocation =
                fx.savedLocationRepository.seed(
                    userId = 10,
                    label = "Home",
                    latitude = savedLat,
                    longitude = savedLon,
                    radiusKm = 1.0,
                )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")
            val justUnderCooldownAgo =
                Instant
                    .now()
                    .minus(
                        PROXIMITY_NOTIFICATION_COOLDOWN.toJavaDuration(),
                    ).plusSeconds(1)
            fx.proximityNotificationRepository.recordEntryAttempted(10, savedLocation.id, 100, justUnderCooldownAgo)
            val (insideLat, insideLon) = insidePoint

            fx.evaluate(latitude = insideLat, longitude = insideLon)

            assertTrue(fx.pushSender.sent.isEmpty(), "cooldown hasn't elapsed yet — must not renotify")
        }
    }

    @Test
    fun `a buyer with multiple saved locations is tracked independently per location`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val (insideLat, insideLon) = insidePoint
            // "Home" is near the telemetry point; "Work" is far away.
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = insideLat,
                longitude = insideLon,
                radiusKm = 1.0,
            )
            val (outsideLat, outsideLon) = outsidePoint
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Work",
                latitude = outsideLat,
                longitude = outsideLon,
                radiusKm = 1.0,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")

            fx.evaluate(latitude = insideLat, longitude = insideLon)

            // Only "Home" should have fired — one push, not two, and not zero.
            assertEquals(1, fx.pushSender.sent.size)
        }
    }

    @Test
    fun `outside candidates are marked with one write per point, however many buyers watch the company`() {
        runBlocking {
            val tx = CountingTransactionalRunner()
            val fx = Fixture(tx)
            val (savedLat, savedLon) = savedPoint
            val watchingBuyers = 25
            repeat(watchingBuyers) { index ->
                val userId = index.toLong()
                fx.favoriteRepository.seedFavorite(companyId = 1, userId = userId)
                fx.savedLocationRepository.seed(
                    userId = userId,
                    label = "Home",
                    latitude = savedLat,
                    longitude = savedLon,
                    radiusKm = 1.0,
                )
            }
            val (outsideLat, outsideLon) = outsidePoint

            fx.evaluateBatch(List(3) { GeoPoint(outsideLat, outsideLon) })

            assertEquals(
                3,
                fx.proximityNotificationRepository.markOutsideCallCount,
                "$watchingBuyers outside candidates over 3 points must cost 3 writes, not ${watchingBuyers * 3}",
            )
            assertEquals(2, tx.transactionCount)
            assertEquals(3, tx.savepointCount)
        }
    }

    @Test
    fun `evaluateBatch fetches favorites and saved locations once per batch, regardless of point count`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val (savedLat, savedLon) = savedPoint
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedLat,
                longitude = savedLon,
                radiusKm = 1.0,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")
            val (insideLat, insideLon) = insidePoint
            val (outsideLat, outsideLon) = outsidePoint

            fx.evaluateBatch(
                listOf(
                    GeoPoint(insideLat, insideLon),
                    GeoPoint(outsideLat, outsideLon),
                    GeoPoint(insideLat, insideLon),
                ),
            )

            assertEquals(
                1,
                fx.favoriteRepository.findUserIdsFavoritingCompanyCallCount,
                "one batch of three points must fetch the favoriting-buyers candidate set exactly once",
            )
            assertEquals(
                1,
                fx.savedLocationRepository.findAllForUsersCallCount,
                "one batch of three points must fetch the saved-locations candidate set exactly once",
            )
            // Still checked against every point individually — the fix removes redundant queries,
            // not redundant distance checks. Point 1 (inside) notifies; point 2 (outside) marks
            // the location as left; point 3 (inside again) is a re-entry, which always renotifies
            // regardless of cooldown (see PROXIMITY_NOTIFICATION_COOLDOWN's own kdoc) — so two
            // pushes total, not one.
            assertEquals(2, fx.pushSender.sent.size)
        }
    }

    @Test
    fun `a push failure never propagates out of evaluate`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val (savedLat, savedLon) = savedPoint
            val savedLocation =
                fx.savedLocationRepository.seed(
                    userId = 10,
                    label = "Home",
                    latitude = savedLat,
                    longitude = savedLon,
                    radiusKm = 1.0,
                )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")
            fx.pushSender.failNextSendTo(
                "buyer-device",
                PermanentPushDeliveryException("fcm rejected the request shape"),
            )
            val (insideLat, insideLon) = insidePoint

            // Must not throw — a real bug here would have crashed the telemetry-ingestion request
            // that calls this.
            fx.evaluate(latitude = insideLat, longitude = insideLon)
            val afterFailedDelivery =
                assertNotNull(
                    fx.proximityNotificationRepository.find(10, savedLocation.id, 100),
                    "the best-effort attempt must persist its cooldown even when push delivery fails",
                )

            fx.evaluate(latitude = insideLat, longitude = insideLon)

            assertEquals(1, fx.proximityNotificationRepository.recordWriteCount)
            assertEquals(
                afterFailedDelivery.lastAttemptedAt,
                fx.proximityNotificationRepository.find(10, savedLocation.id, 100)?.lastAttemptedAt,
                "repeated telemetry during the cooldown must not re-attempt a failed best-effort alert",
            )
        }
    }

    @Test
    fun `an invalid device token self-heals out on a proximity push failure`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val (savedLat, savedLon) = savedPoint
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedLat,
                longitude = savedLon,
                radiusKm = 1.0,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "stale-device")
            fx.pushSender.failNextSendTo("stale-device", InvalidPushTargetException("token gone"))
            val (insideLat, insideLon) = insidePoint

            fx.evaluate(latitude = insideLat, longitude = insideLon)

            assertTrue(fx.deviceInstallationRepository.findAllForUser(10).isEmpty(), "stale token should self-heal out")
        }
    }

    @Test
    fun `overlapping saved locations share a per buyer and vehicle 30-minute cooldown`() {
        runBlocking {
            val fx = Fixture()
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10)
            val (savedLat, savedLon) = savedPoint
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home",
                latitude = savedLat,
                longitude = savedLon,
                radiusKm = 1.0,
            )
            fx.savedLocationRepository.seed(
                userId = 10,
                label = "Home Overlap",
                latitude = savedLat,
                longitude = savedLon,
                radiusKm = 1.5,
            )
            fx.deviceInstallationRepository.seed(userId = 10, installationId = "buyer-device")
            val (insideLat, insideLon) = insidePoint

            fx.evaluate(latitude = insideLat, longitude = insideLon)

            assertEquals(
                1,
                fx.pushSender.sent.size,
                "overlapping saved locations for the same buyer and vehicle must emit only one push",
            )
        }
    }

    @Test
    fun `restricted buyers are skipped while unrestricted buyers still receive proximity pushes`() {
        runBlocking {
            val fx = Fixture(userRestrictionChecker = UserRestrictionChecker { userId -> userId == 10L })
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 10L)
            fx.favoriteRepository.seedFavorite(companyId = 1, userId = 11L)
            val (savedLat, savedLon) = savedPoint
            fx.savedLocationRepository.seed(
                userId = 10L,
                label = "Restricted Home",
                latitude = savedLat,
                longitude = savedLon,
                radiusKm = 1.0,
            )
            fx.savedLocationRepository.seed(
                userId = 11L,
                label = "Unrestricted Home",
                latitude = savedLat,
                longitude = savedLon,
                radiusKm = 1.0,
            )
            fx.deviceInstallationRepository.seed(userId = 10L, installationId = "restricted-device")
            fx.deviceInstallationRepository.seed(userId = 11L, installationId = "active-device")
            val (insideLat, insideLon) = insidePoint

            fx.evaluate(latitude = insideLat, longitude = insideLon)

            assertEquals(1, fx.pushSender.sent.size)
            val sentPush = fx.pushSender.sent.single()
            assertEquals("active-device", sentPush.installationId)
        }
    }
}
