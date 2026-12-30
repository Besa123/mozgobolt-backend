/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.utility

import com.mozgobolt.core.utility.functions.runSuspendCatching
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration

private const val PERIODIC_JITTER_DIVISOR = 10

/**
 * Shared lifecycle owner for repeating background coroutines (retention purgers and outbox
 * workers). Guarantees idempotent [start], clean [stop], exception isolation via
 * [runSuspendCatching], and deterministic per-host jitter so multi-replica pods do not stampede
 * PostgreSQL on identical ticks.
 */
class PeriodicBackgroundTask(
    private val backgroundScope: ApplicationBackgroundScope,
    private val name: String,
) {
    private var job: Job? = null

    /** Launches [block] once under [backgroundScope] if not already running. */
    @Synchronized
    fun start(block: suspend CoroutineScope.() -> Unit) {
        if (job?.isActive == true) return
        job = backgroundScope.launch(CoroutineName(name), block = block)
    }

    /**
     * Runs [action] on a fixed [interval] plus bounded per-host [jitter], isolating non-fatal
     * failures through [onError] so a transient outage never kills the periodic loop.
     */
    @Synchronized
    fun startPeriodic(
        interval: Duration,
        runImmediately: Boolean = false,
        jitter: Duration = defaultPerHostJitter(interval / PERIODIC_JITTER_DIVISOR),
        onError: (Throwable) -> Unit,
        action: suspend () -> Unit,
    ) {
        val effectiveDelay = interval + jitter.coerceAtLeast(Duration.ZERO)
        start {
            if (runImmediately) {
                while (isActive) {
                    runSuspendCatching { action() }.onError(onError)
                    delay(effectiveDelay)
                }
            } else {
                while (isActive) {
                    delay(effectiveDelay)
                    runSuspendCatching { action() }.onError(onError)
                }
            }
        }
    }

    /** Cancels the active background coroutine, if any. */
    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }
}
