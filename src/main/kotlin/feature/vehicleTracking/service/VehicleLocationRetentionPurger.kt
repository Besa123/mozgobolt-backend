/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.vehicleTracking.domain.NoOpVehicleLocationPartitionManager
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationPartitionManager
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationRepository
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}
private val DEFAULT_PURGE_CHECK_INTERVAL = 24.hours

// A completed driving session's location history is kept only long enough to be useful for
// payroll/hours verification — the user's own stated reason for retaining it at all — not as
// permanent analytics. The 30-day clock starts when a session ends, not when each point was
// recorded. A separate stale-session reaper ends assignments after 12 hours without accepted
// telemetry so an abandoned assignment cannot retain history indefinitely.
internal val LOCATION_RETENTION_PERIOD = 30.days
internal val PARTITION_RETENTION_PERIOD = 35.days

/**
 * Purges expired points from both the history table and its durable staging outbox, and maintains
 * weekly `vehicle_locations` partitions (pre-creating upcoming partitions and detaching/dropping
 * expired ones). Runs on a daily interval because the retention window is measured in weeks.
 */
class VehicleLocationRetentionPurger(
    private val repository: VehicleLocationRepository,
    private val outbox: VehicleLocationHistoryOutboxRepository,
    private val tx: TransactionalRunner,
    private val backgroundScope: ApplicationBackgroundScope,
    private val checkInterval: Duration = DEFAULT_PURGE_CHECK_INTERVAL,
    private val retentionPeriod: Duration = LOCATION_RETENTION_PERIOD,
    private val partitionManager: VehicleLocationPartitionManager = NoOpVehicleLocationPartitionManager,
    private val partitionRetentionPeriod: Duration = PARTITION_RETENTION_PERIOD,
) {
    init {
        require(checkInterval.isFinite() && checkInterval > Duration.ZERO) {
            "Vehicle location purge interval must be finite and positive"
        }
        require(retentionPeriod.isFinite() && retentionPeriod > Duration.ZERO) {
            "Vehicle location retention period must be finite and positive"
        }
        require(partitionRetentionPeriod.isFinite() && partitionRetentionPeriod > Duration.ZERO) {
            "Vehicle location partition retention period must be finite and positive"
        }
    }

    private var job: Job? = null

    @Synchronized
    fun start() {
        if (job?.isActive == true) return

        job =
            backgroundScope.launch(CoroutineName("vehicle-location-retention-purger")) {
                ensurePartitionsSafely()
                while (isActive) {
                    delay(checkInterval)
                    ensurePartitionsSafely()
                    // A single failed purge (a transient DB blip) must not permanently kill this
                    // loop, mirroring VehicleLocationHistoryOutboxWorker's own reasoning — every future
                    // interval must still get a chance to run.
                    runSuspendCatching { purge() }
                        .onError { failure ->
                            logger.error(failure) { "Failed to purge stale vehicle locations; retrying next interval" }
                        }
                }
            }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    suspend fun ensurePartitions(): Int = partitionManager.ensurePartitions()

    suspend fun purge(): Int {
        val (databaseNow, deletedRows) =
            tx.transactional {
                val now = outbox.currentDatabaseTime()
                val cutoff = now.minus(retentionPeriod.toJavaDuration())
                now to (repository.purgeOlderThan(cutoff) + outbox.purgeOlderThan(cutoff))
            }
        val partitionCutoff = databaseNow.minus(partitionRetentionPeriod.toJavaDuration())
        partitionManager.dropExpiredPartitions(partitionCutoff)
        return deletedRows
    }

    private suspend fun ensurePartitionsSafely() {
        runSuspendCatching { ensurePartitions() }
            .onError { failure ->
                logger.error(failure) {
                    "Failed to ensure vehicle_locations partitions; retrying next interval"
                }
            }
    }
}
