/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveChange
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEventBatch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

internal const val MAX_PENDING_VEHICLE_STATES_PER_SUBSCRIBER = 512

/**
 * Keeps only the latest pending change per vehicle and drains available changes as one batch.
 * Overflow requests a fresh snapshot instead of silently dropping a vehicle's offline event.
 */
internal class PendingVehicleLocationEvents {
    private val latestByVehicle = LinkedHashMap<Long, VehicleLiveChange>()

    // Payloads live in the map; the conflated channel only wakes the collector.
    private val wakeUp = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var isResyncRequired = false

    fun offer(event: VehicleLiveChange) {
        val shouldWakeUp =
            synchronized(latestByVehicle) {
                if (isResyncRequired) return@synchronized false

                val vehicleId = event.vehicleId
                val isNewVehicle = vehicleId !in latestByVehicle
                if (isNewVehicle && latestByVehicle.size >= MAX_PENDING_VEHICLE_STATES_PER_SUBSCRIBER) {
                    latestByVehicle.clear()
                    isResyncRequired = true
                } else {
                    latestByVehicle.remove(vehicleId)
                    latestByVehicle[vehicleId] = event
                }
                true
            }
        if (shouldWakeUp) wakeUp.trySend(Unit)
    }

    fun requiresResync(): Boolean = isResyncRequired

    fun close(): Boolean = wakeUp.close()

    fun asBatches(): Flow<VehicleLiveEventBatch> =
        flow {
            while (true) {
                val nextBatch = takeNextBatch()
                if (nextBatch != null) {
                    emit(VehicleLiveEventBatch.Changes(nextBatch))
                    continue
                }

                if (requiresResync()) {
                    emit(VehicleLiveEventBatch.ResyncRequired)
                    return@flow
                }
                if (wakeUp.receiveCatching().isClosed) return@flow
            }
        }

    private fun takeNextBatch(): List<VehicleLiveChange>? =
        synchronized(latestByVehicle) {
            if (latestByVehicle.isEmpty()) return@synchronized null
            latestByVehicle.values.toList().also { latestByVehicle.clear() }
        }
}
