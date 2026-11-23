/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.feature.vehicleTracking.domain.model.ActiveVehicleLocationAssignmentSnapshot
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationStateSnapshot
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import kotlin.time.TimeSource

/** Reconciles volatile hub state from the authoritative persisted snapshot. */
internal class InMemoryVehicleLocationSnapshotReconciler(
    private val hub: InMemoryVehicleLocationHub,
) {
    fun reconcile(
        snapshot: VehicleLocationStateSnapshot,
        snapshotStartedAtNanos: Long,
    ) {
        synchronized(hub.stateLock) {
            hub.sweepStaleLocationsLocked(System.nanoTime())

            val activeAssignmentsByVehicle = snapshot.activeAssignments.associateBy { it.vehicleId }
            val latestAssignmentIdsByVehicle =
                snapshot.latestAssignmentIdsByVehicle.toMutableMap().apply {
                    snapshot.activeAssignments.forEach { assignment ->
                        putIfAbsent(assignment.vehicleId, assignment.assignmentId)
                    }
                }
            val latestLocationsByAssignment =
                snapshot.latestLocations
                    .mapNotNull { update -> update.assignmentId?.let { it to update } }
                    .toMap()
            reconcileAssignmentFences(latestAssignmentIdsByVehicle, activeAssignmentsByVehicle, snapshotStartedAtNanos)
            reconcileLocalLocations(
                activeAssignmentsByVehicle,
                latestAssignmentIdsByVehicle,
                latestLocationsByAssignment,
                snapshotStartedAtNanos,
            )

            snapshot.latestLocations.forEach { update ->
                publishReconciledSnapshotLocationLocked(update, snapshotStartedAtNanos)
            }
            reconcileAssignmentLocationSequences(snapshot.activeAssignments)
            hub.sweepStaleLocationsLocked(System.nanoTime())
        }
    }

    private fun reconcileAssignmentFences(
        latestAssignmentIdsByVehicle: Map<Long, Long>,
        activeAssignmentsByVehicle: Map<Long, ActiveVehicleLocationAssignmentSnapshot>,
        snapshotStartedAtNanos: Long,
    ) {
        latestAssignmentIdsByVehicle.forEach { (vehicleId, assignmentId) ->
            val localFence = hub.assignmentFences[vehicleId]
            val currentAssignment =
                activeAssignmentsByVehicle[vehicleId]?.takeIf { it.assignmentId == assignmentId }
            val isEnded = currentAssignment == null
            if (localFence == null ||
                shouldApplyAssignmentSnapshot(
                    localFence = localFence,
                    snapshotAssignmentId = assignmentId,
                    snapshotIsEnded = isEnded,
                    snapshotStartedAtNanos = snapshotStartedAtNanos,
                )
            ) {
                hub.assignmentFences[vehicleId] =
                    InMemoryVehicleLocationHub.AssignmentFence(
                        assignmentId = assignmentId,
                        isEnded = isEnded,
                        updatedAtNanos = snapshotStartedAtNanos,
                        sharesLocationWithCustomers = currentAssignment?.sharesLocationWithCustomers,
                        lastLocationSequence =
                            localFence
                                ?.takeIf { it.assignmentId == assignmentId }
                                ?.lastLocationSequence
                                ?: 0L,
                    )
            }
        }
    }

    private fun reconcileAssignmentLocationSequences(
        activeAssignments: List<ActiveVehicleLocationAssignmentSnapshot>,
    ) {
        activeAssignments.forEach { assignment ->
            val localFence = hub.assignmentFences[assignment.vehicleId] ?: return@forEach
            if (localFence.assignmentId != assignment.assignmentId) return@forEach

            val latestSequence = maxOf(localFence.lastLocationSequence, assignment.lastLocationSequence)
            if (latestSequence == localFence.lastLocationSequence &&
                localFence.sharesLocationWithCustomers == assignment.sharesLocationWithCustomers
            ) {
                return@forEach
            }
            hub.assignmentFences[assignment.vehicleId] =
                localFence.copy(
                    sharesLocationWithCustomers = assignment.sharesLocationWithCustomers,
                    lastLocationSequence = latestSequence,
                )
        }
    }

    private fun shouldApplyAssignmentSnapshot(
        localFence: InMemoryVehicleLocationHub.AssignmentFence,
        snapshotAssignmentId: Long,
        snapshotIsEnded: Boolean,
        snapshotStartedAtNanos: Long,
    ): Boolean =
        when {
            snapshotAssignmentId > localFence.assignmentId -> true
            snapshotAssignmentId < localFence.assignmentId -> false
            snapshotIsEnded -> true
            else -> localFence.updatedAtNanos <= snapshotStartedAtNanos
        }

    private fun reconcileLocalLocations(
        activeAssignmentsByVehicle: Map<Long, ActiveVehicleLocationAssignmentSnapshot>,
        latestAssignmentIdsByVehicle: Map<Long, Long>,
        latestLocationsByAssignment: Map<Long, VehicleLocationUpdate>,
        snapshotStartedAtNanos: Long,
    ) {
        val locations = hub.latestByVehicleId.entries.iterator()
        while (locations.hasNext()) {
            val (vehicleId, location) = locations.next()
            val currentAssignment = activeAssignmentsByVehicle[vehicleId]
            val latestAssignmentId = latestAssignmentIdsByVehicle[vehicleId]
            when {
                location.assignmentIsEndedOrSuperseded(
                    latestAssignmentId,
                    currentAssignment,
                    snapshotStartedAtNanos,
                ) -> {
                    removeReconciledLocationLocked(locations, vehicleId, location)
                }

                location.receivedAtNanos <= snapshotStartedAtNanos &&
                    !location.belongsTo(currentAssignment) -> {
                    removeReconciledLocationLocked(
                        locations = locations,
                        vehicleId = vehicleId,
                        location = location,
                        markAssignmentEnded = currentAssignment?.assignmentId != location.update.assignmentId,
                    )
                }

                location.isStalePublicLocationAccordingToSnapshot(
                    currentAssignment = currentAssignment,
                    latestLocationsByAssignment = latestLocationsByAssignment,
                    snapshotStartedAtNanos = snapshotStartedAtNanos,
                ) -> {
                    removeReconciledLocationLocked(
                        locations = locations,
                        vehicleId = vehicleId,
                        location = location,
                        markAssignmentEnded = false,
                    )
                }

                location.receivedAtNanos <= snapshotStartedAtNanos &&
                    currentAssignment?.sharesLocationWithCustomers == false &&
                    location.update.sharesLocationWithCustomers -> {
                    markLocationPrivateLocked(vehicleId, location)
                }
            }
        }
    }

    private fun publishReconciledSnapshotLocationLocked(
        update: VehicleLocationUpdate,
        snapshotStartedAtNanos: Long,
    ) {
        val startedAt = TimeSource.Monotonic.markNow()
        val assignmentId = update.assignmentId
        val fence = hub.assignmentFences[update.vehicleId]
        val current = hub.latestByVehicleId[update.vehicleId]
        val isFenced =
            assignmentId == null ||
                (
                    fence != null &&
                        (assignmentId < fence.assignmentId ||
                            (assignmentId == fence.assignmentId && fence.isEnded))
                )
        var acceptedUpdateCount = 0
        var subscriberCandidates = 0

        if (!isFenced && current?.isNewerThanSnapshot(update, snapshotStartedAtNanos) != true) {
            val previous = current?.update
            val finalLocation = hub.publishCurrentLocationLocked(update, previous, fence)
            subscriberCandidates =
                hub.publishFinalBatchChangeLocked(
                    InMemoryVehicleLocationHub.BatchVehicleChange(previous, finalLocation),
                )
            acceptedUpdateCount = 1
        }

        hub.metrics.recordLiveMapPublication(
            updateCount = 1,
            acceptedUpdateCount = acceptedUpdateCount,
            subscriberCandidates = subscriberCandidates,
            elapsedNanos = startedAt.elapsedNow().inWholeNanoseconds,
        )
    }

    private fun InMemoryVehicleLocationHub.PublishedLocation.isNewerThanSnapshot(
        snapshotUpdate: VehicleLocationUpdate,
        snapshotStartedAtNanos: Long,
    ): Boolean {
        val snapshotAssignmentId = snapshotUpdate.assignmentId ?: return false
        if (update.assignmentId != snapshotAssignmentId) {
            return update.assignmentId?.let { it > snapshotAssignmentId } == true &&
                receivedAtNanos - snapshotStartedAtNanos > 0
        }

        return when {
            update.locationSequence > 0L && snapshotUpdate.locationSequence > 0L -> {
                update.locationSequence > snapshotUpdate.locationSequence
            }

            update.locationSequence == 0L && snapshotUpdate.locationSequence > 0L -> {
                false
            }

            update.locationSequence > 0L && snapshotUpdate.locationSequence == 0L -> {
                true
            }

            else -> {
                receivedAtNanos - snapshotStartedAtNanos > 0
            }
        }
    }

    private fun markLocationPrivateLocked(
        vehicleId: Long,
        location: InMemoryVehicleLocationHub.PublishedLocation,
    ) {
        val startedAt = TimeSource.Monotonic.markNow()
        val privateLocation = location.update.copy(sharesLocationWithCustomers = false)
        hub.latestByVehicleId[vehicleId] = location.copy(update = privateLocation)
        val subscriberCandidates =
            if (hub.removePubliclyVisibleVehicleLocked(location.update)) {
                hub.publishFinalBatchChangeLocked(
                    InMemoryVehicleLocationHub.BatchVehicleChange(location.update, privateLocation),
                )
            } else {
                0
            }
        hub.metrics.recordLiveMapPublication(
            updateCount = 1,
            acceptedUpdateCount = 1,
            subscriberCandidates = subscriberCandidates,
            elapsedNanos = startedAt.elapsedNow().inWholeNanoseconds,
        )
    }

    private fun removeReconciledLocationLocked(
        locations: MutableIterator<MutableMap.MutableEntry<Long, InMemoryVehicleLocationHub.PublishedLocation>>,
        vehicleId: Long,
        location: InMemoryVehicleLocationHub.PublishedLocation,
        markAssignmentEnded: Boolean = true,
    ) {
        locations.remove()
        if (hub.removePubliclyVisibleVehicleLocked(location.update)) {
            hub.publishFinalBatchChangeLocked(
                InMemoryVehicleLocationHub.BatchVehicleChange(
                    previousLocation = location.update,
                    finalLocation = location.update.copy(sharesLocationWithCustomers = false),
                ),
            )
        }
        if (markAssignmentEnded) {
            location.update.assignmentId?.let { hub.markAssignmentEndedLocked(vehicleId, it, location.update) }
        }
    }

    private fun InMemoryVehicleLocationHub.PublishedLocation.isStalePublicLocationAccordingToSnapshot(
        currentAssignment: ActiveVehicleLocationAssignmentSnapshot?,
        latestLocationsByAssignment: Map<Long, VehicleLocationUpdate>,
        snapshotStartedAtNanos: Long,
    ): Boolean {
        val updateAssignmentId = update.assignmentId ?: return false
        val assignment = currentAssignment ?: return false
        if (!update.sharesLocationWithCustomers || !assignment.sharesLocationWithCustomers) return false
        if (assignment.assignmentId != updateAssignmentId) return false
        if (updateAssignmentId in latestLocationsByAssignment) return false

        return when {
            update.locationSequence > 0L -> update.locationSequence <= assignment.lastLocationSequence
            assignment.lastLocationSequence > 0L -> true
            else -> receivedAtNanos <= snapshotStartedAtNanos
        }
    }

    private fun InMemoryVehicleLocationHub.PublishedLocation.assignmentIsEndedOrSuperseded(
        latestAssignmentId: Long?,
        currentAssignment: ActiveVehicleLocationAssignmentSnapshot?,
        snapshotStartedAtNanos: Long,
    ): Boolean {
        val updateAssignmentId = update.assignmentId ?: return false
        if (latestAssignmentId == null) return receivedAtNanos <= snapshotStartedAtNanos

        return when {
            updateAssignmentId < latestAssignmentId -> true
            updateAssignmentId == latestAssignmentId -> currentAssignment?.assignmentId != latestAssignmentId
            else -> false
        }
    }

    private fun InMemoryVehicleLocationHub.PublishedLocation.belongsTo(
        assignment: ActiveVehicleLocationAssignmentSnapshot?,
    ): Boolean =
        assignment != null &&
            assignment.assignmentId == update.assignmentId &&
            assignment.vendorUserId == update.vendorUserId
}
