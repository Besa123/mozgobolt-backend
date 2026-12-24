/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.feature.vehicleTracking.domain.CellIndexer
import com.mozgobolt.feature.vehicleTracking.domain.LIVE_LOCATION_FRESHNESS
import com.mozgobolt.feature.vehicleTracking.domain.NearbyLocationFeed
import com.mozgobolt.feature.vehicleTracking.domain.NoOpVehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.SphericalPoint
import com.mozgobolt.feature.vehicleTracking.domain.SphericalRadius
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEvent
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationStateSnapshot
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.domain.remainingLiveNanos
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import java.time.Clock
import java.time.Instant
import kotlin.time.TimeSource

internal val LIVE_LOCATION_STALE_AFTER_MILLIS = LIVE_LOCATION_FRESHNESS.toMillis()
internal val LIVE_LOCATION_STALE_AFTER_NANOS = LIVE_LOCATION_FRESHNESS.toNanos()
internal const val ASSIGNMENT_FENCE_RETENTION_MILLIS = 24 * 60 * 60 * 1000L
internal const val ASSIGNMENT_FENCE_RETENTION_NANOS = ASSIGNMENT_FENCE_RETENTION_MILLIS * 1_000_000L

/** Owns latest live locations, assignment fences, and their H3 index. */
@Suppress("TooManyFunctions") // Read, write, and reconciliation transitions share one stateLock.
class InMemoryVehicleLocationHub(
    private val cellIndexer: CellIndexer,
    internal val metrics: VehicleTrackingMetrics = NoOpVehicleTrackingMetrics,
    private val clock: Clock = Clock.systemUTC(),
) : VehicleLocationHub {
    internal data class AssignmentFence(
        val assignmentId: Long,
        val isEnded: Boolean,
        val updatedAtNanos: Long,
        val sharesLocationWithCustomers: Boolean?,
        val lastLocationSequence: Long,
    )

    internal data class PublishedLocation(
        val update: VehicleLocationUpdate,
        val receivedAtNanos: Long,
        val expiresAtNanos: Long,
        val sphericalPoint: SphericalPoint,
    )

    internal data class BatchVehicleChange(
        val previousLocation: VehicleLocationUpdate?,
        val finalLocation: VehicleLocationUpdate,
    )

    private data class BatchPublication(
        val acceptedUpdates: List<VehicleLocationUpdate>,
        val subscriberCandidates: Int,
    )

    internal val stateLock = Any()
    internal val latestByVehicleId = HashMap<Long, PublishedLocation>()
    private val publiclyVisibleVehicleIdsByCell = HashMap<CellId, MutableSet<Long>>()

    // Retain one assignment epoch per observed vehicle so a delayed relay cannot resurrect an ended shift.
    internal val assignmentFences = HashMap<Long, AssignmentFence>()
    private val nearbySubscribers = NearbySubscriberRegistry(stateLock, metrics)
    private val coverageCache = NearbySpatialCoverageCache(cellIndexer)
    private val snapshotReconciler = InMemoryVehicleLocationSnapshotReconciler(this)

    private fun VehicleLocationUpdate.isOlderThan(previous: VehicleLocationUpdate?): Boolean {
        val sameAssignmentPrevious = previous?.takeIf { it.assignmentId == assignmentId } ?: return false
        return hasSequenceBefore(sameAssignmentPrevious)
    }

    private fun VehicleLocationUpdate.hasSequenceBefore(previous: VehicleLocationUpdate): Boolean =
        when {
            previous.locationSequence > 0 && locationSequence == 0L -> {
                true
            }

            previous.locationSequence > 0 && locationSequence > 0 -> {
                locationSequence < previous.locationSequence ||
                    (locationSequence == previous.locationSequence && !sameTelemetryAs(previous))
            }

            locationSequence > 0 && previous.locationSequence == 0L -> {
                false
            }

            else -> {
                recordedAt.isBefore(previous.recordedAt)
            }
        }

    private fun VehicleLocationUpdate.sameTelemetryAs(previous: VehicleLocationUpdate): Boolean =
        idempotencyKey == previous.idempotencyKey &&
            vehicleId == previous.vehicleId &&
            vendorUserId == previous.vendorUserId &&
            assignmentId == previous.assignmentId &&
            locationSequence == previous.locationSequence

    override fun publish(update: VehicleLocationUpdate) {
        publishIfCurrent(update)
    }

    override fun publishIfCurrent(update: VehicleLocationUpdate): Boolean =
        publishBatchIfCurrent(listOf(update)).isNotEmpty()

    override fun publishBatchIfCurrent(updates: List<VehicleLocationUpdate>): List<VehicleLocationUpdate> {
        if (updates.isEmpty()) return emptyList()

        val startedAt = TimeSource.Monotonic.markNow()
        val publication = synchronized(stateLock) { publishBatchLocked(updates) }

        metrics.recordLiveMapPublication(
            updateCount = updates.size,
            acceptedUpdateCount = publication.acceptedUpdates.size,
            subscriberCandidates = publication.subscriberCandidates,
            elapsedNanos = startedAt.elapsedNow().inWholeNanoseconds,
        )
        return publication.acceptedUpdates
    }

    private fun publishBatchLocked(updates: List<VehicleLocationUpdate>): BatchPublication {
        val acceptedUpdates = ArrayList<VehicleLocationUpdate>(updates.size)
        val changesByVehicle = LinkedHashMap<Long, BatchVehicleChange>()
        val receivedAtNanos = System.nanoTime()
        val asOf = clock.instant()

        for (update in updates) {
            val previousLocation = latestByVehicleId[update.vehicleId]?.update
            val fence = assignmentFences[update.vehicleId]
            if (update.isOlderThan(previousLocation) || fence.rejects(update)) continue

            publishCurrentLocationLocked(
                update = update,
                previous = previousLocation,
                fence = fence,
                receivedAtNanos = receivedAtNanos,
                asOf = asOf,
            )?.let { finalLocation ->
                acceptedUpdates += update

                // Reinsert so cross-vehicle event order follows the last accepted update.
                val previousChange = changesByVehicle.remove(update.vehicleId)
                changesByVehicle[update.vehicleId] =
                    previousChange?.copy(finalLocation = finalLocation)
                        ?: BatchVehicleChange(previousLocation, finalLocation)
            }
        }

        val subscriberCandidates =
            changesByVehicle.values.fold(0) { count, change ->
                count + publishFinalBatchChangeLocked(change)
            }
        return BatchPublication(acceptedUpdates, subscriberCandidates)
    }

    internal fun publishFinalBatchChangeLocked(change: BatchVehicleChange): Int {
        val previousPublicLocation =
            change.previousLocation?.takeIf(VehicleLocationUpdate::sharesLocationWithCustomers)
        val finalLocation = change.finalLocation

        if (finalLocation.sharesLocationWithCustomers) {
            val publishedLocation = checkNotNull(latestByVehicleId[finalLocation.vehicleId])
            return nearbySubscribers.publishPositionLocked(
                update = finalLocation,
                previousCell = previousPublicLocation?.cellId,
                point = publishedLocation.sphericalPoint,
            )
        }
        if (previousPublicLocation == null) return 0
        return nearbySubscribers.publishOfflineLocked(previousPublicLocation)
    }

    private fun AssignmentFence?.rejects(update: VehicleLocationUpdate): Boolean {
        if (this == null) return false
        val updateAssignmentId = update.assignmentId ?: return true

        return when {
            updateAssignmentId < assignmentId -> true
            updateAssignmentId > assignmentId -> false
            isEnded -> true
            update.locationSequence == 0L -> lastLocationSequence > 0L
            else -> update.locationSequence <= lastLocationSequence
        }
    }

    internal fun publishCurrentLocationLocked(
        update: VehicleLocationUpdate,
        previous: VehicleLocationUpdate?,
        fence: AssignmentFence?,
        receivedAtNanos: Long = System.nanoTime(),
        asOf: Instant = clock.instant(),
    ): VehicleLocationUpdate? {
        val remainingNanos = update.remainingLiveNanos(asOf)
        if (remainingNanos == 0L) return null
        val assignmentId = update.assignmentId
        val currentSharingPolicy =
            fence?.run {
                if (this.assignmentId == assignmentId) sharesLocationWithCustomers else null
            }
        val currentUpdate =
            currentSharingPolicy?.let { update.copy(sharesLocationWithCustomers = it) } ?: update
        latestByVehicleId[update.vehicleId] =
            PublishedLocation(
                update = currentUpdate,
                receivedAtNanos = receivedAtNanos,
                expiresAtNanos = receivedAtNanos + remainingNanos,
                sphericalPoint = SphericalPoint.fromDegrees(currentUpdate.latitude, currentUpdate.longitude),
            )
        if (currentUpdate.sharesLocationWithCustomers) {
            indexPublicLocationLocked(currentUpdate, previous)
        } else if (previous != null) {
            removePubliclyVisibleVehicleLocked(previous)
        }

        assignmentId?.let {
            val lastLocationSequence =
                fence?.lastLocationSequenceFor(assignmentId) ?: 0L
            assignmentFences[update.vehicleId] =
                AssignmentFence(
                    assignmentId = it,
                    isEnded = false,
                    updatedAtNanos = receivedAtNanos,
                    sharesLocationWithCustomers = currentUpdate.sharesLocationWithCustomers,
                    lastLocationSequence = maxOf(lastLocationSequence, update.locationSequence),
                )
        }
        return currentUpdate
    }

    /** Reconciles the volatile location cache with a persisted database snapshot. */
    fun reconcileSnapshot(
        snapshot: VehicleLocationStateSnapshot,
        snapshotStartedAtNanos: Long,
    ) {
        snapshotReconciler.reconcile(snapshot, snapshotStartedAtNanos)
    }

    private fun removeLocationLocked(
        vehicleId: Long,
        assignmentId: Long?,
    ) {
        val latest = latestByVehicleId[vehicleId]?.update ?: return
        if (assignmentId != null && latest.assignmentId?.let { it != assignmentId } == true) return

        latestByVehicleId.remove(vehicleId)?.let { removed ->
            if (removePubliclyVisibleVehicleLocked(removed.update)) {
                nearbySubscribers.publishOfflineLocked(removed.update)
            }
        }

        assignmentId?.let { markAssignmentEndedLocked(vehicleId, it, latest) }
    }

    internal fun markAssignmentEndedLocked(
        vehicleId: Long,
        assignmentId: Long,
        latest: VehicleLocationUpdate,
    ) {
        val fence = assignmentFences[vehicleId]
        if (fence != null && assignmentId < fence.assignmentId) return
        if (fence?.assignmentId == assignmentId && fence.isEnded) return

        val sharesLocationWithCustomers =
            fence?.run {
                if (this.assignmentId == assignmentId) this.sharesLocationWithCustomers else null
            } ?: latest.sharesLocationWithCustomers
        assignmentFences[vehicleId] =
            AssignmentFence(
                assignmentId = assignmentId,
                isEnded = true,
                updatedAtNanos = System.nanoTime(),
                sharesLocationWithCustomers = sharesLocationWithCustomers,
                lastLocationSequence = fence?.lastLocationSequenceFor(assignmentId) ?: latest.locationSequence,
            )
    }

    override fun markOffline(vehicleId: Long) {
        synchronized(stateLock) {
            if (assignmentFences[vehicleId] != null) return@synchronized
            val hasActiveAssignment = latestByVehicleId[vehicleId]?.run { update.assignmentId != null } == true
            if (hasActiveAssignment) return@synchronized
            removeLocationLocked(vehicleId, assignmentId = null)
        }
    }

    override fun markOffline(
        vehicleId: Long,
        assignmentId: Long,
    ): Boolean =
        synchronized(stateLock) {
            val nowNanos = System.nanoTime()
            val fence = assignmentFences[vehicleId]
            if (fence != null && assignmentId < fence.assignmentId) return@synchronized false

            val latestLocation = latestByVehicleId[vehicleId]
            val latestAssignmentId = latestLocation?.run { update.assignmentId }
            if (latestAssignmentId != null && latestAssignmentId > assignmentId) {
                assignmentFences[vehicleId] =
                    AssignmentFence(
                        assignmentId = latestAssignmentId,
                        isEnded = false,
                        updatedAtNanos = nowNanos,
                        sharesLocationWithCustomers = latestLocation.update.sharesLocationWithCustomers,
                        lastLocationSequence =
                            maxOf(
                                fence?.lastLocationSequenceFor(latestAssignmentId) ?: 0L,
                                latestLocation.update.locationSequence,
                            ),
                    )
                return@synchronized false
            }

            removeLocationLocked(vehicleId, assignmentId)
            val endedFence =
                assignmentFences[vehicleId]
                    ?.takeIf { it.assignmentId == assignmentId }
            assignmentFences[vehicleId] =
                AssignmentFence(
                    assignmentId = assignmentId,
                    isEnded = true,
                    updatedAtNanos = nowNanos,
                    sharesLocationWithCustomers =
                        assignmentFences[vehicleId]?.run {
                            if (this.assignmentId == assignmentId) sharesLocationWithCustomers else null
                        },
                    lastLocationSequence = endedFence?.lastLocationSequence ?: 0L,
                )
            true
        }

    internal fun sweepStaleLocations(nowNanos: Long = System.nanoTime()) {
        synchronized(stateLock) { sweepStaleLocationsLocked(nowNanos) }
    }

    internal fun indexedNearbyCellCount(): Int = nearbySubscribers.indexedCellCount()

    internal fun indexedNearbyQueryGroupCount(): Int = nearbySubscribers.indexedQueryGroupCount()

    internal fun indexedPublicVehicleCount(): Int =
        synchronized(stateLock) { publiclyVisibleVehicleIdsByCell.values.sumOf { it.size } }

    override fun lastKnownLocation(vehicleId: Long): VehicleLocationUpdate? =
        synchronized(stateLock) {
            sweepStaleLocationsLocked(System.nanoTime())
            latestByVehicleId[vehicleId]?.update
        }

    override fun subscribeNear(
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): Flow<VehicleLiveEvent> =
        flow {
            openNearby(latitude, longitude, radiusKm).use { feed -> emitAll(feed.individualEvents()) }
        }

    override fun openNearby(
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): NearbyLocationFeed {
        val cells = coverageCache.cellsFor(latitude, longitude, radiusKm)
        if (cells.isEmpty()) return NearbyLocationFeed(emptyList(), emptyFlow())

        return synchronized(stateLock) {
            sweepStaleLocationsLocked(System.nanoTime())
            nearbySubscribers.openLocked(
                snapshotProvider = { snapshotNearLocked(latitude, longitude, radiusKm, cells) },
                latitude = latitude,
                longitude = longitude,
                radiusKm = radiusKm,
                cells = cells,
            )
        }
    }

    override fun snapshotNear(
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): List<VehicleLocationUpdate> {
        val cells = coverageCache.cellsFor(latitude, longitude, radiusKm)
        if (cells.isEmpty()) return emptyList()

        return synchronized(stateLock) {
            sweepStaleLocationsLocked(System.nanoTime())
            snapshotNearLocked(latitude, longitude, radiusKm, cells)
        }
    }

    private fun snapshotNearLocked(
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
        cells: Set<CellId>,
    ): List<VehicleLocationUpdate> {
        val candidates = ArrayList<VehicleLocationUpdate>()
        val radius = SphericalRadius(latitude, longitude, radiusKm)
        for (cell in cells) {
            appendNearbyCandidates(cell, radius, candidates)
        }
        return candidates
    }

    private fun indexPublicLocationLocked(
        update: VehicleLocationUpdate,
        previous: VehicleLocationUpdate?,
    ) {
        if (previous?.sharesLocationWithCustomers == true && previous.cellId != update.cellId) {
            removePublicVehicleFromCellLocked(previous.cellId, update.vehicleId)
        }
        publiclyVisibleVehicleIdsByCell.getOrPut(update.cellId) { HashSet() }.add(update.vehicleId)
    }

    private fun appendNearbyCandidates(
        cell: CellId,
        radius: SphericalRadius,
        candidates: MutableList<VehicleLocationUpdate>,
    ) {
        val vehicleIds = publiclyVisibleVehicleIdsByCell[cell] ?: return
        for (vehicleId in vehicleIds) {
            val location = latestByVehicleId[vehicleId] ?: continue
            if (isNearbyCandidate(cell = cell, radius = radius, location = location)) {
                candidates.add(location.update)
            }
        }
    }

    private fun isNearbyCandidate(
        cell: CellId,
        radius: SphericalRadius,
        location: PublishedLocation,
    ): Boolean {
        val update = location.update
        if (!update.sharesLocationWithCustomers || update.cellId != cell) return false
        return radius.contains(location.sphericalPoint)
    }

    internal fun removePubliclyVisibleVehicleLocked(update: VehicleLocationUpdate): Boolean {
        if (!update.sharesLocationWithCustomers) return false
        removePublicVehicleFromCellLocked(update.cellId, update.vehicleId)
        return true
    }

    private fun removePublicVehicleFromCellLocked(
        cellId: CellId,
        vehicleId: Long,
    ) {
        val vehicleIds = publiclyVisibleVehicleIdsByCell[cellId] ?: return
        vehicleIds.remove(vehicleId)
        if (vehicleIds.isEmpty()) publiclyVisibleVehicleIdsByCell.remove(cellId)
    }

    internal fun sweepStaleLocationsLocked(nowNanos: Long) {
        val iterator = latestByVehicleId.entries.iterator()
        while (iterator.hasNext()) {
            val observed = iterator.next().value
            if (nowNanos - observed.expiresAtNanos < 0L) continue

            iterator.remove()
            if (removePubliclyVisibleVehicleLocked(observed.update)) {
                nearbySubscribers.publishOfflineLocked(observed.update)
            }
        }
    }

    /** Evicts expired assignment fences for vehicles absent from [latestByVehicleId]. Called off hot paths. */
    fun sweepExpiredFences(nowNanos: Long = System.nanoTime()) {
        synchronized(stateLock) {
            sweepExpiredFencesLocked(nowNanos)
        }
    }

    internal fun sweepExpiredFencesLocked(nowNanos: Long) {
        assignmentFences.entries.removeIf { (vehicleId, fence) ->
            !latestByVehicleId.containsKey(vehicleId) &&
                nowNanos - fence.updatedAtNanos >= ASSIGNMENT_FENCE_RETENTION_NANOS
        }
    }
}
