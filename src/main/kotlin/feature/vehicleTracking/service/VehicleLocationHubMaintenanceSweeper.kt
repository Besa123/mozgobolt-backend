/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

private val logger = KotlinLogging.logger {}
private val DEFAULT_MAINTENANCE_INTERVAL = 1.minutes

/** Reclaims stale in-memory live positions. Assignment fences follow durable assignment IDs. */
class VehicleLocationHubMaintenanceSweeper(
    private val hub: InMemoryVehicleLocationHub,
    private val backgroundScope: ApplicationBackgroundScope,
    private val sweepInterval: Duration = DEFAULT_MAINTENANCE_INTERVAL,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val initialDelay: Duration = defaultPerHostJitter(sweepInterval / 2),
) {
    init {
        require(sweepInterval.isFinite() && sweepInterval > Duration.ZERO) {
            "Vehicle location maintenance interval must be finite and positive"
        }
        require(initialDelay.isFinite() && initialDelay >= Duration.ZERO) {
            "Initial delay must be finite and non-negative"
        }
    }

    private var job: Job? = null

    @Synchronized
    fun start() {
        if (job?.isActive == true) return

        job =
            backgroundScope.launch(dispatcher + CoroutineName("vehicle-location-hub-maintenance")) {
                if (initialDelay > Duration.ZERO) {
                    delay(initialDelay)
                }
                while (isActive) {
                    delay(sweepInterval)
                    runSuspendCatching {
                        hub.sweepStaleLocations()
                        hub.sweepExpiredFences()
                    }.onError { failure ->
                        logger.error(failure) { "Failed to sweep vehicle-location hub state; retrying next interval" }
                    }
                }
            }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }
}
