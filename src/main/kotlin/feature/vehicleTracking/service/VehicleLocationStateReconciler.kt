/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationRepository
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import java.time.Duration as JavaDuration

private val logger = KotlinLogging.logger {}
private val DEFAULT_RECONCILIATION_INTERVAL = 30.seconds

/** Rehydrates and periodically repairs this instance's volatile live-location cache from PostgreSQL. */
class VehicleLocationStateReconciler(
    private val repository: VehicleLocationRepository,
    private val tx: TransactionalRunner,
    private val hub: InMemoryVehicleLocationHub,
    private val backgroundScope: ApplicationBackgroundScope,
    private val reconciliationInterval: Duration = DEFAULT_RECONCILIATION_INTERVAL,
    private val initialDelay: Duration = defaultPerHostJitter(reconciliationInterval / 2),
) {
    private var job: Job? = null

    init {
        require(reconciliationInterval.isFinite() && reconciliationInterval > Duration.ZERO) {
            "Reconciliation interval must be finite and positive"
        }
        require(initialDelay.isFinite() && initialDelay >= Duration.ZERO) {
            "Initial delay must be finite and non-negative"
        }
    }

    /** Loads persisted state before the instance begins serving live-map requests. */
    suspend fun reconcile() {
        val snapshotStartedAtNanos = System.nanoTime()
        val snapshot =
            tx.transactionalReadOnlySnapshot {
                repository.findLiveStateSnapshot(
                    staleAfter = JavaDuration.ofMillis(LIVE_LOCATION_STALE_AFTER_MILLIS),
                )
            }
        hub.reconcileSnapshot(snapshot, snapshotStartedAtNanos)
    }

    /** Repairs events missed during a Valkey reconnect from the durable latest-history snapshot. */
    @Synchronized
    fun start() {
        if (job?.isActive == true) return

        job =
            backgroundScope.launch(CoroutineName("vehicle-location-state-reconciler")) {
                if (initialDelay > Duration.ZERO) {
                    delay(initialDelay)
                }
                while (isActive) {
                    delay(reconciliationInterval)
                    runSuspendCatching { reconcile() }
                        .onError { failure ->
                            logger.error(failure) {
                                "Failed to reconcile the live-location cache; retrying next interval"
                            }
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
