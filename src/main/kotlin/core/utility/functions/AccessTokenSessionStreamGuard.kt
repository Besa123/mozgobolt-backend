/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.utility.functions

import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private val DEFAULT_SESSION_RECHECK_INTERVAL = Duration.ofSeconds(30)

/** Collects [action] until the access token expires, its session family is revoked, or the flow completes. */
suspend fun <T> Flow<T>.collectWhileAccessSessionActive(
    userId: Long,
    familyId: String,
    accessTokenExpiresAt: Instant,
    validator: AccessTokenSessionValidator,
    recheckInterval: Duration = DEFAULT_SESSION_RECHECK_INTERVAL,
    action: suspend (T) -> Unit,
) {
    require(recheckInterval > Duration.ZERO) { "Session recheck interval must be positive" }
    val recheckIntervalMillis = recheckInterval.toMillis().coerceAtLeast(1L)

    coroutineScope {
        val revoked = AtomicBoolean(false)
        val collectorJob = AtomicReference<Job?>(null)
        // Subscribe before checking validator.isActive so a concurrent revocation cannot be missed.
        val revocationWatcher: Job =
            launch(start = CoroutineStart.UNDISPATCHED) {
                if (validator.revocationEventsFor(userId, familyId).firstOrNull() != null) {
                    revoked.set(true)
                    collectorJob.get()?.cancel()
                }
            }
        try {
            if (!revoked.get() && validator.isActive(userId, familyId, accessTokenExpiresAt)) {
                val collector = launch { collect(action) }
                collectorJob.set(collector)
                awaitCollectorUntilRevokedOrExpired(
                    collector = collector,
                    revoked = revoked,
                    recheckIntervalMillis = recheckIntervalMillis,
                    isStillActive = { validator.isActive(userId, familyId, accessTokenExpiresAt) },
                )
            }
        } finally {
            revocationWatcher.cancel()
        }
    }
}

private suspend fun awaitCollectorUntilRevokedOrExpired(
    collector: Job,
    revoked: AtomicBoolean,
    recheckIntervalMillis: Long,
    isStillActive: suspend () -> Boolean,
) {
    if (revoked.get()) {
        collector.cancelAndJoin()
        return
    }
    while (collector.isActive) {
        val hasCollectorCompleted =
            withTimeoutOrNull(recheckIntervalMillis) {
                collector.join()
                true
            } ?: false
        if (hasCollectorCompleted) return

        if (revoked.get() || !isStillActive()) {
            collector.cancelAndJoin()
            return
        }
    }
    collector.join()
}
