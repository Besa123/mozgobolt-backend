/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.compliance.domain.UserRestrictionChecker
import com.mozgobolt.feature.proximityNotification.domain.ProximityAlertService
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertBatch
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertPoint
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentTelemetryPort
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleShiftPauseService
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentPauseInterval
import com.mozgobolt.feature.vehicleTracking.domain.CellIndexer
import com.mozgobolt.feature.vehicleTracking.domain.GpsPlausibility
import com.mozgobolt.feature.vehicleTracking.domain.NoOpVehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingService
import com.mozgobolt.feature.vehicleTracking.domain.isFreshAtReceipt
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryDispatchPlan
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryError
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryPoint
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

class VehicleTrackingServiceI(
    private val vehicleAssignmentService: VehicleAssignmentService,
    private val vehicleRepository: VehicleRepository,
    private val cellIndexer: CellIndexer,
    private val hub: VehicleLocationHub,
    private val outbox: VehicleLocationHistoryOutboxRepository,
    private val proximityAlertService: ProximityAlertService,
    private val tx: TransactionalRunner,
    private val metrics: VehicleTrackingMetrics = NoOpVehicleTrackingMetrics,
    private val wakeHistoryOutbox: () -> Unit = {},
    private val locationRepository: VehicleLocationRepository? = null,
    private val vehicleAssignmentTelemetry: VehicleAssignmentTelemetryPort =
        VehicleAssignmentTelemetryPort { _, _, _ -> true },
    private val vehicleShiftPauseService: VehicleShiftPauseService? =
        vehicleAssignmentService as? VehicleShiftPauseService,
    private val userRestrictionChecker: UserRestrictionChecker = UserRestrictionChecker { false },
) : VehicleTrackingService {
    private data class TelemetryContext(
        val assignment: VehicleAssignment,
        val companyId: Long?,
    )

    override suspend fun prepareTelemetry(
        vendorUserId: Long,
        sessionFamilyId: String,
        points: List<TelemetryPoint>,
    ): AppResult<TelemetryDispatchPlan, TelemetryError> =
        measureTelemetryStage(metrics::recordTelemetryPreparation) {
            tx.transactional {
                prepareTelemetryInTransaction(vendorUserId, sessionFamilyId, points)
            }
        }

    private suspend fun prepareTelemetryInTransaction(
        vendorUserId: Long,
        sessionFamilyId: String,
        points: List<TelemetryPoint>,
    ): AppResult<TelemetryDispatchPlan, TelemetryError> {
        if (userRestrictionChecker.isProcessingRestricted(vendorUserId)) {
            return AppResult.Error(TelemetryError.PROCESSING_RESTRICTED)
        }
        val context =
            when (val contextResult = resolveTelemetryContext(vendorUserId, sessionFamilyId)) {
                is AppResult.Error -> return contextResult
                is AppResult.Success -> contextResult.data
            }
        val lockedAssignment =
            when (
                val lockResult =
                    lockAndLoadTelemetryAssignment(
                        assignmentId = context.assignment.id,
                        vendorUserId = vendorUserId,
                        sessionFamilyId = sessionFamilyId,
                    )
            ) {
                is AppResult.Error -> return lockResult
                is AppResult.Success -> lockResult.data
            }
        val pauseIntervals =
            if (lockedAssignment.trackingPaused) {
                emptyList()
            } else {
                vehicleShiftPauseService?.findPauseIntervals(lockedAssignment.id).orEmpty()
            }
        val requestReceivedAt = outbox.currentDatabaseTime()
        val lastKnown = resolveLastKnownLocation(lockedAssignment)
        val plausible =
            TelemetryPlausibilityFilter(cellIndexer).filter(
                assignment = lockedAssignment,
                vendorUserId = vendorUserId,
                points = filterExistingClientEventIds(points),
                requestReceivedAt = requestReceivedAt,
                lastKnown = lastKnown,
                pauseIntervals = pauseIntervals,
            )
        return reserveSequenceRange(
            assignment = lockedAssignment,
            vendorUserId = vendorUserId,
            sessionFamilyId = sessionFamilyId,
            updates = plausible.allUpdates,
        ).mapSuspend { dispatchUpdates ->
            val dispatchLiveUpdates =
                dispatchUpdates
                    .takeLast(plausible.liveUpdates.size)
                    .filter(VehicleLocationUpdate::isFreshAtReceipt)
            outbox.enqueue(dispatchUpdates)
            TelemetryDispatchPlan(
                vehicleId = lockedAssignment.vehicleId,
                assignmentId = lockedAssignment.id,
                companyId = context.companyId,
                sharesLocationWithCustomers = lockedAssignment.sharesLocationWithCustomers,
                updates = dispatchUpdates,
                liveUpdates = dispatchLiveUpdates,
            )
        }
    }

    private suspend fun lockAndLoadTelemetryAssignment(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
    ): AppResult<VehicleAssignment, TelemetryError> {
        // Lock the assignment row (FOR NO KEY UPDATE) before clientEventId deduplication so
        // concurrent duplicate retries serialize and cannot burn sequence gaps.
        val isLocked =
            vehicleAssignmentTelemetry.lockActiveAssignmentForTelemetry(
                assignmentId = assignmentId,
                vendorUserId = vendorUserId,
                sessionFamilyId = sessionFamilyId,
            )
        if (!isLocked) {
            return AppResult.Error(resolveAssignmentLockFailure(vendorUserId, assignmentId, sessionFamilyId))
        }
        val lockedAssignment =
            vehicleAssignmentService.findActiveForVendor(vendorUserId)
                ?.takeIf { it.id == assignmentId }
        return lockedAssignment?.let { AppResult.Success(it) }
            ?: AppResult.Error(TelemetryError.NOT_LINKED_TO_VEHICLE)
    }

    private suspend fun filterExistingClientEventIds(points: List<TelemetryPoint>): List<TelemetryPoint> {
        val candidateKeys = points.mapNotNullTo(HashSet()) { it.clientEventId }
        if (candidateKeys.isEmpty()) return points
        val existingKeys =
            outbox.findExistingIdempotencyKeys(candidateKeys) +
                locationRepository?.findExistingIdempotencyKeys(candidateKeys).orEmpty()
        return if (existingKeys.isEmpty()) {
            points
        } else {
            points.filter { it.clientEventId !in existingKeys }
        }
    }

    private suspend fun resolveTelemetryContext(
        vendorUserId: Long,
        sessionFamilyId: String,
    ): AppResult<TelemetryContext, TelemetryError> {
        val assignmentAndCompany =
            tx.transactional {
                setSystemRlsScopeInCurrentTransaction()
                vehicleAssignmentService.findActiveForVendor(vendorUserId)?.let { assignment ->
                    assignment to vehicleRepository.findById(assignment.vehicleId)?.companyId
                }
            } ?: return AppResult.Error(TelemetryError.NOT_LINKED_TO_VEHICLE)
        val (assignment, companyId) = assignmentAndCompany
        if (assignment.sessionFamilyId != null && assignment.sessionFamilyId != sessionFamilyId) {
            return AppResult.Error(TelemetryError.SHIFT_OWNED_BY_ANOTHER_SESSION)
        }
        return AppResult.Success(TelemetryContext(assignment, companyId))
    }

    private suspend fun resolveLastKnownLocation(assignment: VehicleAssignment): VehicleLocationUpdate? {
        val fromHub =
            hub
                .lastKnownLocation(assignment.vehicleId)
                ?.takeIf { it.assignmentId == null || it.assignmentId == assignment.id }
        val resolved = fromHub ?: locationRepository?.findLatestForAssignment(assignment.id) ?: return null
        return if (resolved.recordedAt.isAfter(resolved.receivedAt)) {
            resolved.copy(recordedAt = resolved.receivedAt)
        } else {
            resolved
        }
    }

    private suspend fun reserveSequenceRange(
        assignment: VehicleAssignment,
        vendorUserId: Long,
        sessionFamilyId: String,
        updates: List<VehicleLocationUpdate>,
    ): AppResult<List<VehicleLocationUpdate>, TelemetryError> {
        if (updates.isEmpty()) return AppResult.Success(emptyList())

        val reservation =
            vehicleAssignmentService.reserveTelemetrySequences(
                assignmentId = assignment.id,
                vendorUserId = vendorUserId,
                sessionFamilyId = sessionFamilyId,
                pointCount = updates.size,
            ) ?: return AppResult.Error(resolveAssignmentLockFailure(vendorUserId, assignment.id, sessionFamilyId))

        return AppResult.Success(
            updates.mapIndexed { index, update ->
                update.copy(
                    locationSequence = reservation.firstSequence + index,
                    receivedAt = reservation.receivedAt,
                )
            },
        )
    }

    override suspend fun publishTelemetry(plan: TelemetryDispatchPlan) {
        measureTelemetryStage(metrics::recordTelemetryPostCommit) {
            val publishedUpdates =
                if (plan.liveUpdates.isNotEmpty()) {
                    hub.publishBatchIfCurrent(plan.liveUpdates)
                } else {
                    emptyList()
                }
            if (plan.updates.isNotEmpty()) {
                metrics.recordHistoryPointsStaged(plan.updates.size)
                wakeHistoryOutbox()
            }

            val proximityAlertCompanyId =
                plan.companyId?.takeIf {
                    plan.sharesLocationWithCustomers && publishedUpdates.isNotEmpty()
                }
            if (proximityAlertCompanyId != null) {
                val latestReservedLocationSequence = plan.liveUpdates.last().locationSequence
                measureTelemetryStage(metrics::recordProximityAlertEvaluation) {
                    proximityAlertService.evaluateBatch(
                        ProximityAlertBatch(
                            vehicleId = plan.vehicleId,
                            assignmentId = plan.assignmentId,
                            companyId = proximityAlertCompanyId,
                            latestReservedLocationSequence = latestReservedLocationSequence,
                            points =
                                publishedUpdates.map { update ->
                                    ProximityAlertPoint(
                                        locationSequence = update.locationSequence,
                                        geoPoint = GeoPoint(update.latitude, update.longitude),
                                    )
                                },
                        ),
                    )
                }
            }
        }
    }

    private suspend fun resolveAssignmentLockFailure(
        vendorUserId: Long,
        expectedAssignmentId: Long,
        sessionFamilyId: String,
    ): TelemetryError {
        val currentAssignment = vehicleAssignmentService.findActiveForVendor(vendorUserId)
        return if (isOwnedByAnotherSession(currentAssignment, expectedAssignmentId, sessionFamilyId)) {
            TelemetryError.SHIFT_OWNED_BY_ANOTHER_SESSION
        } else {
            TelemetryError.NOT_LINKED_TO_VEHICLE
        }
    }

    private fun isOwnedByAnotherSession(
        currentAssignment: VehicleAssignment?,
        expectedAssignmentId: Long,
        sessionFamilyId: String,
    ): Boolean =
        currentAssignment?.let { current ->
            current.id == expectedAssignmentId &&
                current.sessionFamilyId != null &&
                current.sessionFamilyId != sessionFamilyId
        } == true
}

private suspend fun <T> measureTelemetryStage(
    recordDuration: (Long) -> Unit,
    block: suspend () -> T,
): T {
    val startedAt = TimeSource.Monotonic.markNow()
    return runSuspendCatching(
        onFinally = { recordDuration(startedAt.elapsedNow().inWholeNanoseconds) },
        block = block,
    ).fold(
        onSuccess = { it },
        onError = { throw it },
    )
}

private data class PlausibleUpdates(
    val allUpdates: List<VehicleLocationUpdate>,
    val liveUpdates: List<VehicleLocationUpdate>,
)

private class TelemetryPlausibilityFilter(
    private val cellIndexer: CellIndexer,
) {
    private data class Context(
        val assignment: VehicleAssignment,
        val vendorUserId: Long,
        val requestReceivedAt: Instant,
        val futureTimestampShift: Duration,
        val pauseIntervals: List<VehicleAssignmentPauseInterval>,
    )

    private data class State(
        val previousPoint: VehicleLocationUpdate?,
        val highestClientSequence: Long? = previousPoint?.clientSequence,
        val acceptedPoint: VehicleLocationUpdate? = null,
    )

    fun filter(
        assignment: VehicleAssignment,
        vendorUserId: Long,
        points: List<TelemetryPoint>,
        requestReceivedAt: Instant,
        lastKnown: VehicleLocationUpdate?,
        pauseIntervals: List<VehicleAssignmentPauseInterval> = emptyList(),
    ): PlausibleUpdates {
        val orderedPoints =
            deduplicateByClientEventId(points)
                .sortedWith(compareBy<TelemetryPoint> { it.recordedAt }.thenBy { it.clientSequence ?: Long.MAX_VALUE })
        val latestRecordedAt = orderedPoints.maxOfOrNull(TelemetryPoint::recordedAt)
        val futureTimestampShift =
            latestRecordedAt?.run {
                if (isAfter(requestReceivedAt)) Duration.between(this, requestReceivedAt) else Duration.ZERO
            } ?: Duration.ZERO
        val (historicalPoints, forwardPoints) =
            if (lastKnown == null) {
                emptyList<TelemetryPoint>() to orderedPoints
            } else {
                orderedPoints.partition { it.recordedAt.plus(futureTimestampShift).isBefore(lastKnown.recordedAt) }
            }
        val context =
            Context(
                assignment = assignment,
                vendorUserId = vendorUserId,
                requestReceivedAt = requestReceivedAt,
                futureTimestampShift = futureTimestampShift,
                pauseIntervals = pauseIntervals,
            )
        val historicalUpdates = evaluatePlausibility(context, historicalPoints, initialPreviousPoint = null)
        val boundedHistoricalUpdates =
            if (lastKnown == null) {
                historicalUpdates
            } else {
                historicalUpdates.dropLastWhile { candidate ->
                    !GpsPlausibility.isPlausibleMovement(
                        previous = candidate,
                        candidateLatitude = lastKnown.latitude,
                        candidateLongitude = lastKnown.longitude,
                        candidateRecordedAt = lastKnown.recordedAt,
                        candidateReceivedAt = lastKnown.receivedAt,
                    )
                }
            }
        val forwardUpdates = evaluatePlausibility(context, forwardPoints, initialPreviousPoint = lastKnown)
        val allUpdates =
            buildList {
                addAll(boundedHistoricalUpdates)
                addAll(forwardUpdates)
            }
        return PlausibleUpdates(
            allUpdates = allUpdates,
            liveUpdates = forwardUpdates,
        )
    }

    private fun evaluatePlausibility(
        context: Context,
        points: List<TelemetryPoint>,
        initialPreviousPoint: VehicleLocationUpdate?,
    ): List<VehicleLocationUpdate> {
        if (points.isEmpty()) return emptyList()
        return points
            .asSequence()
            .runningFold(State(previousPoint = initialPreviousPoint)) { state, point ->
                state.consider(context, point)
            }
            .drop(1)
            .mapNotNull(State::acceptedPoint)
            .toList()
    }

    private fun State.consider(
        context: Context,
        point: TelemetryPoint,
    ): State {
        val assignment = context.assignment
        val movementRecordedAt = point.recordedAt.plus(context.futureTimestampShift)
        val rejection =
            rejectionReason(
                context = context,
                state = this,
                point = point,
                movementRecordedAt = movementRecordedAt,
            )
        if (rejection != null) {
            logger.warn { "$rejection for vehicle ${assignment.vehicleId}" }
            return copy(acceptedPoint = null)
        }

        val effectiveRecordedAt =
            if (point.recordedAt.isAfter(context.requestReceivedAt)) {
                context.requestReceivedAt
            } else {
                point.recordedAt
            }
        val acceptedPoint =
            VehicleLocationUpdate(
                vehicleId = assignment.vehicleId,
                vendorUserId = context.vendorUserId,
                latitude = point.latitude,
                longitude = point.longitude,
                recordedAt = effectiveRecordedAt,
                receivedAt = context.requestReceivedAt,
                cellId = cellIndexer.cellFor(point.latitude, point.longitude),
                assignmentId = assignment.id,
                sharesLocationWithCustomers = assignment.sharesLocationWithCustomers,
                idempotencyKey = point.clientEventId ?: UUID.randomUUID(),
                clientSequence = point.clientSequence,
            )
        return State(
            previousPoint = acceptedPoint.copy(recordedAt = movementRecordedAt),
            highestClientSequence = point.clientSequence ?: highestClientSequence,
            acceptedPoint = acceptedPoint,
        )
    }

    private fun rejectionReason(
        context: Context,
        state: State,
        point: TelemetryPoint,
        movementRecordedAt: Instant,
    ): String? =
        when {
            context.assignment.trackingPaused -> {
                "Dropping telemetry while assignment tracking is paused"
            }

            isOutsideAssignmentWindow(point.recordedAt, context.assignment) -> {
                "Dropping telemetry outside assignment active window"
            }

            isInsidePauseInterval(point.recordedAt, context.pauseIntervals) -> {
                "Dropping telemetry recorded during a pause interval"
            }

            !GpsPlausibility.isTimestampWithinWindow(point.recordedAt, context.requestReceivedAt) -> {
                "Dropping telemetry outside allowed offline-age / future-skew window"
            }

            hasNonMonotonicClientSequence(state.highestClientSequence, point) -> {
                "Dropping telemetry with non-monotonic client sequence"
            }

            !GpsPlausibility.isPlausibleMovement(
                previous = state.previousPoint,
                candidateLatitude = point.latitude,
                candidateLongitude = point.longitude,
                candidateRecordedAt = movementRecordedAt,
                candidateReceivedAt = context.requestReceivedAt,
            ) -> {
                "Dropping an implausible GPS jump"
            }

            else -> {
                null
            }
        }

    private fun isOutsideAssignmentWindow(
        recordedAt: Instant,
        assignment: VehicleAssignment,
    ): Boolean =
        recordedAt.isBefore(assignment.startedAt) ||
            (assignment.endedAt != null && recordedAt.isAfter(assignment.endedAt))

    private fun isInsidePauseInterval(
        recordedAt: Instant,
        pauseIntervals: List<VehicleAssignmentPauseInterval>,
    ): Boolean =
        pauseIntervals.any { interval ->
            !recordedAt.isBefore(interval.pausedAt) &&
                (interval.resumedAt == null || !recordedAt.isAfter(interval.resumedAt))
        }

    private fun hasNonMonotonicClientSequence(
        highestClientSequence: Long?,
        candidate: TelemetryPoint,
    ): Boolean {
        val candidateSeq = candidate.clientSequence ?: return false
        val previousSeq = highestClientSequence ?: return false
        return candidateSeq <= previousSeq
    }

    private fun deduplicateByClientEventId(points: List<TelemetryPoint>): List<TelemetryPoint> {
        val seenEventIds = HashSet<UUID>()
        return points.filter { point ->
            val eventId = point.clientEventId
            eventId == null || seenEventIds.add(eventId)
        }
    }
}
