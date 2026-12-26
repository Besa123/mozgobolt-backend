/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.feature.vehicleTracking.domain.CellIndexer
import com.mozgobolt.feature.vehicleTracking.domain.NearbyLocationFeed
import com.mozgobolt.feature.vehicleTracking.domain.SphericalPoint
import com.mozgobolt.feature.vehicleTracking.domain.SphericalRadius
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoPoint
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveChange
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEvent
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEventBatch
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.domain.snapToCellCenter
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion

internal const val MAX_SUBSCRIBER_GROUPS = 4_096

/**
 * Owns nearby query groups and their independent subscriptions. The hub's lock must be held for
 * methods ending in `Locked` so group snapshots, membership, and location changes stay atomic.
 */
internal class NearbySubscriberRegistry(
    private val stateLock: Any,
    private val cellIndexer: CellIndexer,
    private val metrics: VehicleTrackingMetrics,
    private val maxSubscriberGroups: Int = MAX_SUBSCRIBER_GROUPS,
) {
    private data class NearbyQuery(
        val latitude: Double,
        val longitude: Double,
        val radiusKm: Double,
    )

    /** Shared visibility/snapshot state for one exact viewport; each member retains its own queue. */
    private class SubscriberGroup(
        val query: NearbyQuery,
        val radius: SphericalRadius,
        val cells: Set<CellId>,
        initialLocations: Collection<VehicleLocationUpdate>,
    ) {
        val visibleLocationsByVehicle =
            LinkedHashMap<Long, VehicleLocationUpdate>(initialLocations.size).apply {
                initialLocations.forEach { location -> put(location.vehicleId, location) }
            }
        private var snapshotCache: List<VehicleLocationUpdate>? = currentSnapshot()

        // Publishing scans all members; disconnect removal is comparatively rare.
        val subscribers = ArrayList<Subscriber>()

        fun snapshot(): List<VehicleLocationUpdate> = snapshotCache ?: currentSnapshot().also { snapshotCache = it }

        fun canDeliverPosition(position: VehicleLocationUpdate): Boolean {
            val current = visibleLocationsByVehicle[position.vehicleId] ?: return false
            return current.assignmentId == position.assignmentId
        }

        fun putVisibleLocation(update: VehicleLocationUpdate): VehicleLocationUpdate? {
            val previous = visibleLocationsByVehicle.put(update.vehicleId, update)
            if (previous != update) snapshotCache = null
            return previous
        }

        fun removeVisibleLocation(vehicleId: Long): VehicleLocationUpdate? =
            visibleLocationsByVehicle.remove(vehicleId).also { removed ->
                if (removed != null) snapshotCache = null
            }

        private fun currentSnapshot(): List<VehicleLocationUpdate> =
            buildList(visibleLocationsByVehicle.size) {
                addAll(visibleLocationsByVehicle.values)
            }
    }

    private data class Subscriber(
        val group: SubscriberGroup,
        val pending: PendingVehicleLocationEvents = PendingVehicleLocationEvents(),
    )

    private val groupsByQuery = HashMap<NearbyQuery, SubscriberGroup>()
    private val groupsByCell = HashMap<CellId, MutableSet<SubscriberGroup>>()

    /**
     * The snapshot provider is called under [stateLock] only when this exact viewport has no group.
     * It must remain a cheap in-memory query.
     */
    fun openLocked(
        snapshotProvider: (GeoPoint) -> List<VehicleLocationUpdate>,
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
        cells: Set<CellId>? = null,
    ): NearbyLocationFeed {
        val center = cellIndexer.snapToCellCenter(latitude, longitude)
        val query = NearbyQuery(center.latitude, center.longitude, radiusKm)
        val existingGroup = groupsByQuery[query]
        if (existingGroup == null && groupsByQuery.size >= maxSubscriberGroups) {
            return NearbyLocationFeed(
                snapshot = emptyList(),
                eventBatches = flowOf(VehicleLiveEventBatch.ResyncRequired),
                currentSnapshot = { emptyList() },
                authorizeHandoff = { _, _ -> false },
            )
        }
        val group =
            existingGroup
                ?: createGroup(
                    query = query,
                    cells = cells ?: cellIndexer.cellsWithin(center.latitude, center.longitude, radiusKm),
                    snapshot = snapshotProvider(center),
                )
        val snapshot = group.snapshot()
        val subscriber = Subscriber(group)
        group.subscribers.add(subscriber)
        metrics.liveMapSubscriberOpened()

        val events =
            subscriber.pending
                .asBatches()
                .map { batch -> recheckVisibility(group, batch) }
                .onCompletion { remove(subscriber) }
        return NearbyLocationFeed(
            snapshot = snapshot,
            eventBatches = events,
            currentSnapshot = { synchronized(stateLock) { group.snapshot() } },
            authorizeHandoff = { positions, handoff ->
                synchronized(stateLock) {
                    if (!positions.all { group.canDeliverPosition(it) }) {
                        false
                    } else {
                        handoff()
                        true
                    }
                }
            },
            onClose = { remove(subscriber) },
        )
    }

    private fun recheckVisibility(
        group: SubscriberGroup,
        batch: VehicleLiveEventBatch,
    ): VehicleLiveEventBatch {
        if (batch !is VehicleLiveEventBatch.Changes) return batch
        return synchronized(stateLock) {
            if (batch.events.all { group.canDeliver(it) }) return@synchronized batch
            VehicleLiveEventBatch.Changes(
                batch.events.map { event ->
                    if (group.canDeliver(event)) event else VehicleLiveEvent.Offline(event.vehicleId)
                },
            )
        }
    }

    private fun SubscriberGroup.canDeliver(event: VehicleLiveChange): Boolean =
        when (event) {
            is VehicleLiveEvent.Offline -> {
                true
            }

            is VehicleLiveEvent.Position -> {
                canDeliverPosition(event.update)
            }
        }

    private fun createGroup(
        query: NearbyQuery,
        cells: Set<CellId>,
        snapshot: List<VehicleLocationUpdate>,
    ): SubscriberGroup {
        val group =
            SubscriberGroup(
                query = query,
                radius = SphericalRadius(query.latitude, query.longitude, query.radiusKm),
                cells = cells,
                initialLocations = snapshot,
            )
        groupsByQuery[query] = group
        cells.forEach { cell -> groupsByCell.getOrPut(cell) { HashSet() }.add(group) }
        return group
    }

    fun publishPositionLocked(
        update: VehicleLocationUpdate,
        previousCell: CellId?,
        point: SphericalPoint,
    ): Int {
        val event = VehicleLiveEvent.Position(update)
        val currentCellGroups = groupsByCell[update.cellId].orEmpty()
        val previousCellGroups =
            if (previousCell == null || previousCell == update.cellId) {
                emptySet()
            } else {
                groupsByCell[previousCell].orEmpty()
            }
        var candidates = 0

        currentCellGroups.forEach { group ->
            deliverPosition(group, event, point)
            candidates += group.subscribers.size
        }
        previousCellGroups.forEach { group ->
            if (group !in currentCellGroups) {
                deliverPosition(group, event, point)
                candidates += group.subscribers.size
            }
        }
        return candidates
    }

    fun publishOfflineLocked(update: VehicleLocationUpdate): Int =
        notifyOfflineGroups(update.cellId, VehicleLiveEvent.Offline(update.vehicleId))

    fun indexedCellCount(): Int = synchronized(stateLock) { groupsByCell.size }

    fun indexedQueryGroupCount(): Int = synchronized(stateLock) { groupsByQuery.size }

    private fun remove(subscriber: Subscriber) {
        synchronized(stateLock) {
            if (!subscriber.pending.close()) return@synchronized

            val group = subscriber.group
            group.subscribers.remove(subscriber)
            if (group.subscribers.isEmpty()) {
                groupsByQuery.remove(group.query)
                group.cells.forEach { cell ->
                    val cellGroups = groupsByCell[cell] ?: return@forEach
                    cellGroups.remove(group)
                    if (cellGroups.isEmpty()) groupsByCell.remove(cell)
                }
            }
            metrics.liveMapSubscriberClosed()
        }
    }

    private fun notifyOfflineGroups(
        cell: CellId,
        event: VehicleLiveEvent.Offline,
    ): Int {
        val groups = groupsByCell[cell] ?: return 0
        var candidates = 0
        groups.forEach { group ->
            deliverOffline(group, event)
            candidates += group.subscribers.size
        }
        return candidates
    }

    private fun deliverPosition(
        group: SubscriberGroup,
        event: VehicleLiveEvent.Position,
        point: SphericalPoint,
    ) {
        val update = event.update
        if (group.radius.contains(point)) {
            val previousUpdate = group.putVisibleLocation(update)
            if (previousUpdate?.idempotencyKey != update.idempotencyKey) {
                notifyGroupSubscribers(group, event)
            }
            return
        }

        if (group.removeVisibleLocation(update.vehicleId) != null) {
            notifyGroupSubscribers(group, VehicleLiveEvent.Offline(update.vehicleId))
        }
    }

    private fun deliverOffline(
        group: SubscriberGroup,
        event: VehicleLiveEvent.Offline,
    ) {
        if (group.removeVisibleLocation(event.vehicleId) != null) notifyGroupSubscribers(group, event)
    }

    private fun notifyGroupSubscribers(
        group: SubscriberGroup,
        event: VehicleLiveChange,
    ) {
        group.subscribers.forEach { subscriber ->
            if (!subscriber.pending.requiresResync()) subscriber.pending.offer(event)
        }
    }
}
