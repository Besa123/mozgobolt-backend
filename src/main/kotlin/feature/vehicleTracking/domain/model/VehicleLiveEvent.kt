/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain.model

/**
 * What a live subscriber ([com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub]'s
 * `subscribeNear`) can receive — a position, or a signal that a vehicle just went
 * offline (its driving session ended) and should be removed from whatever map is watching it.
 * Snapshots (that same hub's `snapshotNear`) stay [VehicleLocationUpdate]-only — an
 * offline vehicle is simply absent from a fresh snapshot, so only the *live* path needs to
 * represent "it just left" as an explicit event. [ResyncRequired] asks a slow subscriber to
 * reconnect and receive a fresh snapshot instead of retaining an unbounded pending event set.
 */
sealed interface VehicleLiveEvent {
    data class Position(
        val update: VehicleLocationUpdate,
    ) : VehicleLiveChange {
        override val vehicleId: Long
            get() = update.vehicleId
    }

    data class Offline(
        override val vehicleId: Long,
    ) : VehicleLiveChange

    data object ResyncRequired : VehicleLiveEvent
}

/** A vehicle state change; resync control messages are deliberately not changes. */
sealed interface VehicleLiveChange : VehicleLiveEvent {
    val vehicleId: Long
}

/** Latest pending changes drained together for one nearby subscriber. */
sealed interface VehicleLiveEventBatch {
    /** Contains at most one current state per vehicle. */
    data class Changes(
        val events: List<VehicleLiveChange>,
    ) : VehicleLiveEventBatch

    /** The subscriber exceeded its bounded pending-state capacity and must reopen from a snapshot. */
    data object ResyncRequired : VehicleLiveEventBatch
}
