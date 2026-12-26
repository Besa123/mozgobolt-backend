/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEvent
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEventBatch
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import java.util.concurrent.atomic.AtomicBoolean

/** An initial nearby snapshot and its already-registered live subscription. */
class NearbyLocationFeed(
    /** Current buyer-visible vehicle positions in the requested area. */
    val snapshot: List<VehicleLocationUpdate>,
    /** Batches of position/offline changes, or a resync request, captured after the snapshot handoff. */
    val eventBatches: Flow<VehicleLiveEventBatch>,
    private val currentSnapshot: () -> List<VehicleLocationUpdate> = { snapshot },
    private val authorizeHandoff: (List<VehicleLocationUpdate>, () -> Unit) -> Boolean = { _, handoff ->
        handoff()
        true
    },
    private val onClose: () -> Unit = {},
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    /** Reads the current public projection before delivery, so a captured pin cannot outlive known withdrawal. */
    internal fun snapshotForDelivery(): List<VehicleLocationUpdate> = currentSnapshot()

    /** The handoff only appends prepared bytes. It must not suspend or write to a socket. */
    internal fun handoffIfVisible(
        positions: List<VehicleLocationUpdate>,
        handoff: () -> Unit,
    ): Boolean = authorizeHandoff(positions, handoff)

    /** Flattens the batches for consumers that need individual hub events. */
    internal fun individualEvents(): Flow<VehicleLiveEvent> =
        flow {
            eventBatches.collect { batch ->
                when (batch) {
                    is VehicleLiveEventBatch.Changes -> batch.events.forEach { emit(it) }
                    VehicleLiveEventBatch.ResyncRequired -> emit(VehicleLiveEvent.ResyncRequired)
                }
            }
        }

    override fun close() {
        if (closed.compareAndSet(false, true)) onClose()
    }
}

/**
 * Fast path: the latest known location per vehicle, broadcast in-memory with no database
 * round-trip. Durable history is a separate, slower path ([VehicleLocationRepository] +
 * `VehicleLocationHistoryOutboxWorker`) — this hub is volatile and is rebuilt from persisted
 * history after a server restart.
 *
 * A Facade over geospatial partitioning on the read side: [subscribeNear]/[snapshotNear] callers
 * ask "what's near this point" in plain lat/lon and never know a [CellIndexer] is involved —
 * that's an implementation detail, swappable without touching routes or this feature's DI wiring
 * beyond `di/`. Nearby snapshots and events use the buyer-visible coordinate projection. Raw
 * telemetry stays available to [lastKnownLocation] for internal movement validation.
 */
interface VehicleLocationHub {
    /** Publishes a location update to the in-memory live-location state. */
    fun publish(update: VehicleLocationUpdate)

    /**
     * Publishes a point only if it belongs to the vehicle's current assignment session.
     * Implementations that do not track assignment sessions may use the default behavior.
     */
    fun publishIfCurrent(update: VehicleLocationUpdate): Boolean {
        publish(update)
        return true
    }

    /**
     * Applies updates in input order and returns the subset accepted by this instance's live
     * projection. Implementations may coalesce each vehicle to its final accepted position within
     * this batch. This is not an all-or-nothing operation and does not determine history eligibility.
     */
    fun publishBatchIfCurrent(updates: List<VehicleLocationUpdate>): List<VehicleLocationUpdate> =
        updates.filter(::publishIfCurrent)

    /**
     * Signals that [vehicleId]'s driving session just ended: removes it from nearby snapshots
     * (so it stops being reported as "currently here" — and so this hub doesn't
     * keep an ever-growing entry per vehicle that has *ever* driven, only ones currently active)
     * and emits [VehicleLiveEvent.Offline] to anyone subscribed near its last known position, so
     * an already-connected viewer removes it immediately rather than seeing a frozen, stale pin
     * until their connection happens to reconnect. A vehicle with no last-known location (never
     * published, or already marked offline) is a safe no-op.
     */
    fun markOffline(vehicleId: Long)

    /**
     * Assignment-scoped form used by shift mutations. Implementations can ignore an offline
     * notification that arrives after a newer assignment has already published.
     */
    fun markOffline(
        vehicleId: Long,
        assignmentId: Long,
    ): Boolean {
        markOffline(vehicleId)
        return true
    }

    /**
     * Re-opens the assignment fence for an active, resumed shift so subsequent updates with higher
     * sequence numbers can be published again after a pause-induced [markOffline].
     */
    fun resumeAssignment(
        vehicleId: Long,
        assignmentId: Long,
    ) {}

    /**
     * Resolves an ephemeral live-map [alias] to its active, customer-sharing vehicle ID across the
     * current and previous 900-second alias buckets, or returns `null` when unknown, paused, or offline.
     */
    fun resolveActiveVehicleIdByAlias(
        alias: String,
        codec: LiveVehicleAliasCodec,
    ): Long? = null

    /** The vehicle's own last published location, regardless of anyone's viewport — `null` if it
     * has never published, or if its session has since ended (see [markOffline]). Used to
     * sanity-check the *next* point against, not for display. */
    fun lastKnownLocation(vehicleId: Long): VehicleLocationUpdate?

    /**
     * Live positions or offline events for a vehicle currently within [radiusKm] of the given point
     * (or that was, at the moment it went offline). Intermediate positions within one publish batch
     * may be coalesced to the vehicle's final state. A slow subscriber may also receive
     * [VehicleLiveEvent.ResyncRequired] and should reopen the feed to receive a fresh snapshot.
     */
    fun subscribeNear(
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): Flow<VehicleLiveEvent>

    /** The latest known location of every vehicle currently within [radiusKm] of the given point. */
    fun snapshotNear(
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): List<VehicleLocationUpdate>

    /**
     * Opens a live subscription and captures its initial snapshot as one handoff. Implementations
     * with concurrent publishers should register the subscription before returning the snapshot.
     */
    fun openNearby(
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): NearbyLocationFeed =
        NearbyLocationFeed(
            snapshot = snapshotNear(latitude, longitude, radiusKm),
            eventBatches =
                subscribeNear(latitude, longitude, radiusKm).map { event ->
                    when (event) {
                        is VehicleLiveEvent.Position -> VehicleLiveEventBatch.Changes(listOf(event))
                        is VehicleLiveEvent.Offline -> VehicleLiveEventBatch.Changes(listOf(event))
                        VehicleLiveEvent.ResyncRequired -> VehicleLiveEventBatch.ResyncRequired
                    }
                },
        )
}
