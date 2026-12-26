/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.service

import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionSavepointFailure
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_COMPANY_ID
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_SAVED_LOCATION_ID
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_TYPE
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_VEHICLE_ID
import com.mozgobolt.core.domain.push.PushEventType
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.compliance.domain.UserRestrictionChecker
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.proximityNotification.domain.ProximityAlertCandidateRepository
import com.mozgobolt.feature.proximityNotification.domain.ProximityAlertService
import com.mozgobolt.feature.proximityNotification.domain.ProximityBoundingBox
import com.mozgobolt.feature.proximityNotification.domain.ProximityChunkSequenceFence
import com.mozgobolt.feature.proximityNotification.domain.ProximityNotificationClaimResult
import com.mozgobolt.feature.proximityNotification.domain.ProximityNotificationRepository
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertBatch
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertPoint
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityNotificationCandidate
import com.mozgobolt.feature.savedLocation.domain.model.SavedLocationConstraints
import com.mozgobolt.feature.savedLocation.domain.model.UserSavedLocation
import com.mozgobolt.feature.vehicleTracking.domain.NoOpVehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.haversineKm
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoBounds
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.math.abs
import kotlin.math.cos
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}

private const val CONSERVATIVE_KM_PER_LATITUDE_DEGREE = 110.0
private const val POLAR_LATITUDE_THRESHOLD = 89.0
private const val FULL_LONGITUDE_SPAN_DEGREES = 360.0
internal const val PROXIMITY_POINTS_PER_TRANSACTION = 10

// Deliberately longer than VehiclePingServiceI's PING_COOLDOWN (5 minutes): a ping is a direct,
// time-sensitive signal between two people who both just acted; this is a passive background
// reminder about a vehicle that may simply be dwelling in the area for a while (e.g. parked at a
// market for an hour) — renotifying every few minutes for that would be exactly the notification
// spam this feature exists to avoid. Internal, not private, so tests can assert the exact
// boundary the same way LiveRequestParser's MAX_RADIUS_KM and VehiclePingServiceI's PING_COOLDOWN
// already do.
internal val PROXIMITY_NOTIFICATION_COOLDOWN = 30.minutes

/**
 * Matches a vehicle's live telemetry against the saved locations of users who favorited its
 * company, and pushes "it's nearby" to anyone whose watched area the vehicle just entered.
 *
 * Candidate narrowing (see [evaluateBatch]) runs one indexed join query per batch, before any
 * distance math. Each state chunk then revalidates candidate IDs while holding `FOR KEY SHARE`
 * locks on the matched `company_favorites` rows (never locking `companies`), so an unfavorite
 * serializes and cannot recreate cleared proximity state. A buyer who never favorited this
 * company, or has no saved locations, is never even considered —
 * this is deliberately not an H3-covering-cell index over saved locations, which would be solving
 * for a scale (many thousands of saved locations) this app doesn't have yet.
 *
 * Candidate matching and distance calculations happen before the write transactions. State changes
 * commit in bounded point chunks; each point's outside update and notification claim is savepoint-
 * isolated so one failed operation does not block later points. Pushes run after each chunk commits.
 *
 * [evaluateBatch] catches and logs operational failures so they do not fail the synchronous
 * telemetry-ingestion path ([com.mozgobolt.feature.vehicleTracking.service.VehicleTrackingServiceI]).
 * Caller cancellation is preserved.
 */
class ProximityAlertServiceI(
    private val candidateRepository: ProximityAlertCandidateRepository,
    private val proximityNotificationRepository: ProximityNotificationRepository,
    private val deviceInstallationService: DeviceInstallationService,
    private val tx: TransactionalRunner,
    private val metrics: VehicleTrackingMetrics = NoOpVehicleTrackingMetrics,
    private val userRestrictionChecker: UserRestrictionChecker = UserRestrictionChecker { false },
) : ProximityAlertService {
    private data class PointCandidatePartitions(
        val point: ProximityAlertPoint,
        val inside: List<UserSavedLocation>,
        val outside: List<UserSavedLocation>,
    )

    private data class PendingProximityPushes(
        val savedLocations: List<UserSavedLocation>,
        val claimedLocationIds: Set<Long>,
    )

    private sealed interface PointChunkResult {
        data class Committed(
            val pendingPushes: List<PendingProximityPushes>,
        ) : PointChunkResult

        data object FenceRejected : PointChunkResult

        data object TransactionFailed : PointChunkResult
    }

    override suspend fun evaluateBatch(batch: ProximityAlertBatch) {
        runSuspendCatching {
            if (batch.points.isEmpty()) return@runSuspendCatching
            val boundingBox = computeBatchBoundingBox(batch.points)
            val candidates =
                measureProximityPhase(metrics::recordProximityCandidateLookup) {
                    tx.transactional {
                        setTenantCompanyIdInCurrentTransaction(batch.companyId)
                        val rawCandidates =
                            candidateRepository.findSavedLocationsForCompany(batch.companyId, boundingBox)
                        filterUnrestrictedCandidates(rawCandidates)
                    }
                }
            if (candidates.isEmpty()) return@runSuspendCatching

            batch.points.chunked(PROXIMITY_POINTS_PER_TRANSACTION).forEach { points ->
                val pointCandidates =
                    measureProximityPhase(metrics::recordProximityCandidatePartition) {
                        partitionCandidates(points, candidates)
                    }
                processPointChunk(batch, pointCandidates)
            }
        }.foldSuspend(
            onSuccess = {},
            onError = { throwable ->
                logger.warn(throwable) { "Proximity evaluation failed for vehicle ${batch.vehicleId}" }
            },
        )
    }

    private suspend fun processPointChunk(
        batch: ProximityAlertBatch,
        pointChunk: List<PointCandidatePartitions>,
    ) {
        val result =
            measureProximityPhase(metrics::recordProximityStateChunk) {
                runSuspendCatching {
                    tx.transactionalWithOutcome {
                        processPointChunkOutcome(batch, pointChunk)
                    }
                }.foldSuspend(
                    onSuccess = { it },
                    onError = { throwable ->
                        if (throwable is TransactionSavepointFailure) throw throwable
                        logStateChunkFailure(
                            batch = batch,
                            firstSequence = pointChunk.first().point.locationSequence,
                            lastSequence = pointChunk.last().point.locationSequence,
                            throwable = throwable,
                        )
                        PointChunkResult.TransactionFailed
                    },
                )
            }

        when (result) {
            is PointChunkResult.Committed -> {
                dispatchPendingPushes(batch, result.pendingPushes)
            }

            PointChunkResult.FenceRejected -> {
                logger.warn {
                    "Proximity sequence fence could not be persisted for vehicle ${batch.vehicleId}, " +
                        "sequences ${pointChunk.first().point.locationSequence}-" +
                        pointChunk.last().point.locationSequence
                }
            }

            PointChunkResult.TransactionFailed -> {}
        }
    }

    private suspend fun processPointChunkOutcome(
        batch: ProximityAlertBatch,
        pointChunk: List<PointCandidatePartitions>,
    ): TransactionOutcome<PointChunkResult> {
        setTenantCompanyIdInCurrentTransaction(batch.companyId)
        val candidateIds =
            pointChunk
                .asSequence()
                .flatMap { candidate -> (candidate.inside + candidate.outside).asSequence() }
                .map(UserSavedLocation::id)
                .toSet()
        val currentCandidateIds =
            measureProximityPhase(metrics::recordProximityCandidateLookup) {
                candidateRepository.lockCurrentSavedLocationIdsForCompany(
                    companyId = batch.companyId,
                    candidateIds = candidateIds,
                )
            }
        if (currentCandidateIds.isEmpty()) {
            return TransactionOutcome.Commit(PointChunkResult.Committed(emptyList()))
        }

        val currentPointChunk =
            pointChunk.map { candidate ->
                candidate.copy(
                    inside = candidate.inside.filter { it.id in currentCandidateIds },
                    outside = candidate.outside.filter { it.id in currentCandidateIds },
                )
            }
        val sequenceFence =
            proximityNotificationRepository.createChunkSequenceFence(
                batch = batch,
                points = pointChunk.map(PointCandidatePartitions::point),
            )
        val pendingPushes = processPointChunkState(batch, currentPointChunk, sequenceFence)
        return if (proximityNotificationRepository.persistChunkSequenceFence(batch, sequenceFence)) {
            TransactionOutcome.Commit(PointChunkResult.Committed(pendingPushes))
        } else {
            TransactionOutcome.Rollback(PointChunkResult.FenceRejected)
        }
    }

    private suspend fun processPointChunkState(
        batch: ProximityAlertBatch,
        pointChunk: List<PointCandidatePartitions>,
        sequenceFence: ProximityChunkSequenceFence,
    ): List<PendingProximityPushes> {
        val claimedPushes = ArrayList<PendingProximityPushes>()
        pointChunk.forEach { pointCandidate ->
            markOutsideInSavepoint(batch, pointCandidate, sequenceFence)
            val claimedLocationIds =
                claimEntryNotificationsInSavepoint(batch, pointCandidate, sequenceFence)
            if (claimedLocationIds.isNotEmpty()) {
                claimedPushes += PendingProximityPushes(pointCandidate.inside, claimedLocationIds)
            }
        }
        return claimedPushes
    }

    private suspend fun dispatchPendingPushes(
        batch: ProximityAlertBatch,
        pendingPushes: List<PendingProximityPushes>,
    ) {
        measureProximityPhase(metrics::recordProximityNotificationDispatch) {
            pendingPushes.forEach { pending ->
                notifyClaimedLocations(
                    vehicleId = batch.vehicleId,
                    companyId = batch.companyId,
                    savedLocations = pending.savedLocations,
                    claimedLocationIds = pending.claimedLocationIds,
                )
            }
        }
    }

    private fun partitionCandidates(
        points: List<ProximityAlertPoint>,
        candidates: List<UserSavedLocation>,
    ): List<PointCandidatePartitions> =
        points.map { point ->
            val (inside, outside) = candidates.partition { it.covers(point.geoPoint) }
            PointCandidatePartitions(
                point = point,
                inside = inside,
                outside = outside,
            )
        }

    private suspend fun filterUnrestrictedCandidates(candidates: List<UserSavedLocation>): List<UserSavedLocation> {
        if (candidates.isEmpty()) return emptyList()
        val restrictedBuyerIds =
            candidates
                .map(UserSavedLocation::userId)
                .distinct()
                .filter { buyerUserId -> userRestrictionChecker.isProcessingRestricted(buyerUserId) }
                .toSet()
        return if (restrictedBuyerIds.isEmpty()) {
            candidates
        } else {
            candidates.filter { candidate -> candidate.userId !in restrictedBuyerIds }
        }
    }

    private fun logStateChunkFailure(
        batch: ProximityAlertBatch,
        firstSequence: Long,
        lastSequence: Long,
        throwable: Throwable,
    ) {
        logger.warn(throwable) {
            "Proximity state chunk failed for vehicle ${batch.vehicleId}, sequences $firstSequence-$lastSequence"
        }
    }

    private suspend fun markOutsideInSavepoint(
        batch: ProximityAlertBatch,
        pointCandidate: PointCandidatePartitions,
        sequenceFence: ProximityChunkSequenceFence,
    ) {
        if (pointCandidate.outside.isEmpty()) return

        val completedFence =
            runSuspendCatching {
                tx.savepoint {
                    proximityNotificationRepository.markOutside(
                        batch = batch,
                        point = pointCandidate.point,
                        savedLocationIds = pointCandidate.outside.map(UserSavedLocation::id),
                        sequenceFence = sequenceFence,
                    )
                }
            }.foldSuspend(
                onSuccess = { it },
                onError = { throwable ->
                    if (throwable is TransactionSavepointFailure) throw throwable
                    logger.warn(throwable) {
                        "Marking vehicle ${batch.vehicleId} outside " +
                            "${pointCandidate.outside.size} saved locations failed"
                    }
                    null
                },
            )
        if (completedFence === sequenceFence) sequenceFence.recordProcessed(pointCandidate.point)
    }

    private suspend fun claimEntryNotificationsInSavepoint(
        batch: ProximityAlertBatch,
        pointCandidate: PointCandidatePartitions,
        sequenceFence: ProximityChunkSequenceFence,
    ): Set<Long> {
        if (pointCandidate.inside.isEmpty()) return emptySet()

        val result =
            runSuspendCatching {
                tx.savepoint {
                    val attemptedAt = proximityNotificationRepository.currentDatabaseTime()
                    proximityNotificationRepository.claimEntryNotifications(
                        batch = batch,
                        point = pointCandidate.point,
                        candidates =
                            pointCandidate.inside.map { savedLocation ->
                                ProximityNotificationCandidate(
                                    buyerUserId = savedLocation.userId,
                                    savedLocationId = savedLocation.id,
                                )
                            },
                        attemptedAt = attemptedAt,
                        cooldownCutoff = attemptedAt.minus(PROXIMITY_NOTIFICATION_COOLDOWN.toJavaDuration()),
                        sequenceFence = sequenceFence,
                    )
                }
            }.foldSuspend(
                onSuccess = { it },
                onError = { throwable ->
                    if (throwable is TransactionSavepointFailure) throw throwable
                    logger.warn(throwable) {
                        "Proximity claim batch failed for ${pointCandidate.inside.size} " +
                            "saved locations, vehicle ${batch.vehicleId}"
                    }
                    null
                },
            )

        if (result !is ProximityNotificationClaimResult.Processed) return emptySet()
        sequenceFence.recordProcessed(pointCandidate.point)
        return result.claimedLocationIds
    }

    private suspend fun notifyClaimedLocations(
        vehicleId: Long,
        companyId: Long,
        savedLocations: List<UserSavedLocation>,
        claimedLocationIds: Set<Long>,
    ) {
        savedLocations.forEach { savedLocation ->
            if (savedLocation.id !in claimedLocationIds) return@forEach
            runSuspendCatching {
                notifyBuyerViaPush(
                    buyerUserId = savedLocation.userId,
                    companyId = companyId,
                    vehicleId = vehicleId,
                    savedLocationId = savedLocation.id,
                )
            }.onError { throwable ->
                logger.warn(throwable) {
                    "Proximity push failed for saved location ${savedLocation.id}, vehicle $vehicleId"
                }
            }
        }
    }

    private suspend fun notifyBuyerViaPush(
        buyerUserId: Long,
        companyId: Long,
        vehicleId: Long,
        savedLocationId: Long,
    ) {
        deviceInstallationService.sendPush(
            buyerUserId,
            mapOf(
                PUSH_DATA_KEY_TYPE to PushEventType.PROXIMITY_ALERT.name,
                PUSH_DATA_KEY_COMPANY_ID to companyId.toString(),
                PUSH_DATA_KEY_VEHICLE_ID to vehicleId.toString(),
                PUSH_DATA_KEY_SAVED_LOCATION_ID to savedLocationId.toString(),
            ),
        )
    }
}

private fun computeBatchBoundingBox(points: List<ProximityAlertPoint>): ProximityBoundingBox {
    val minPointLat = points.minOf { it.geoPoint.latitude }
    val maxPointLat = points.maxOf { it.geoPoint.latitude }
    val minPointLon = points.minOf { it.geoPoint.longitude }
    val maxPointLon = points.maxOf { it.geoPoint.longitude }

    val latDelta = SavedLocationConstraints.MAX_RADIUS_KM / CONSERVATIVE_KM_PER_LATITUDE_DEGREE
    val minLat = (minPointLat - latDelta).coerceAtLeast(GeoBounds.MIN_LATITUDE)
    val maxLat = (maxPointLat + latDelta).coerceAtMost(GeoBounds.MAX_LATITUDE)
    val maxAbsLat = maxOf(abs(minLat), abs(maxLat))

    val (minLon, maxLon) =
        if (maxAbsLat >= POLAR_LATITUDE_THRESHOLD) {
            GeoBounds.MIN_LONGITUDE to GeoBounds.MAX_LONGITUDE
        } else {
            val lonDelta =
                SavedLocationConstraints.MAX_RADIUS_KM /
                    (CONSERVATIVE_KM_PER_LATITUDE_DEGREE * cos(Math.toRadians(maxAbsLat)))
            val rawMinLon = minPointLon - lonDelta
            val rawMaxLon = maxPointLon + lonDelta
            when {
                rawMaxLon - rawMinLon >= FULL_LONGITUDE_SPAN_DEGREES -> {
                    GeoBounds.MIN_LONGITUDE to GeoBounds.MAX_LONGITUDE
                }

                rawMinLon < GeoBounds.MIN_LONGITUDE -> {
                    rawMinLon + FULL_LONGITUDE_SPAN_DEGREES to rawMaxLon
                }

                rawMaxLon > GeoBounds.MAX_LONGITUDE -> {
                    rawMinLon to rawMaxLon - FULL_LONGITUDE_SPAN_DEGREES
                }

                else -> {
                    rawMinLon to rawMaxLon
                }
            }
        }
    return ProximityBoundingBox(
        minLatitude = minLat,
        maxLatitude = maxLat,
        minLongitude = minLon,
        maxLongitude = maxLon,
    )
}

private fun UserSavedLocation.covers(point: GeoPoint): Boolean =
    abs(point.latitude - latitude) * CONSERVATIVE_KM_PER_LATITUDE_DEGREE <= radiusKm &&
        haversineKm(
            lat1 = point.latitude,
            lon1 = point.longitude,
            lat2 = latitude,
            lon2 = longitude,
        ) <= radiusKm

private suspend fun <T> measureProximityPhase(
    recordDuration: (Long) -> Unit,
    block: suspend () -> T,
): T {
    val startedAt = TimeSource.Monotonic.markNow()
    return try {
        block()
    } finally {
        recordDuration(startedAt.elapsedNow().inWholeNanoseconds)
    }
}
