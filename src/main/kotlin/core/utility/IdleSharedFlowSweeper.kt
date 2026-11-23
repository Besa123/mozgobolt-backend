/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.utility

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

// Purely a maintenance concern with no user-visible latency requirement — a coarse interval
// keeps this from ever being a meaningful cost, while still reclaiming idle entries well within
// a single long-running process's lifetime rather than only at restart.
internal val DEFAULT_SWEEP_INTERVAL = 15.minutes

/** Runs an owner-provided, atomic sweep of idle shared-flow state on an application-owned loop. */
class IdleSharedFlowSweeper(
    private val backgroundScope: ApplicationBackgroundScope,
    private val sweep: () -> Unit,
    private val sweepInterval: Duration = DEFAULT_SWEEP_INTERVAL,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private var job: Job? = null

    init {
        require(sweepInterval.isFinite() && sweepInterval > Duration.ZERO) {
            "Shared-flow sweep interval must be finite and positive"
        }
    }

    /** Starts periodic cleanup if it is not already running. */
    @Synchronized
    fun start() {
        if (job?.isActive == true) return

        job =
            backgroundScope.launch(dispatcher + CoroutineName("idle-shared-flow-sweeper")) {
                while (isActive) {
                    delay(sweepInterval)
                    // A single failed sweep must not permanently kill this loop — every future
                    // interval still gets a chance to run, mirroring this codebase's other
                    // periodic background loops (e.g. VehicleLocationRetentionPurger).
                    runSuspendCatching { sweepOnce() }
                        .onError { logger.error(it) { "Failed to sweep idle flows; retrying next interval" } }
                }
            }
    }

    /** Stops periodic cleanup and clears its job reference. */
    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    internal fun sweepOnce() {
        sweep()
    }
}
