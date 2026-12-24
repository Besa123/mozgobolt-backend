/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.utility

import com.mozgobolt.core.utility.functions.runSyncCatching
import java.net.InetAddress
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private const val NON_NEGATIVE_INT_MASK = 0x7fff_ffffL

/** Computes a bounded deterministic per-host jitter duration from [maxJitter] and [hostSeed]. */
fun defaultPerHostJitter(
    maxJitter: Duration,
    hostSeed: String = defaultHostSeed(),
): Duration {
    if (!maxJitter.isFinite() || maxJitter <= Duration.ZERO) return Duration.ZERO
    val maxMillis = maxJitter.inWholeMilliseconds
    if (maxMillis <= 0L) return Duration.ZERO
    val nonNegativeHash = hostSeed.hashCode().toLong() and NON_NEGATIVE_INT_MASK
    return (nonNegativeHash % (maxMillis + 1L)).milliseconds
}

/** Returns a deterministic host/process seed string for per-host startup/sweep jittering. */
fun defaultHostSeed(): String {
    val resolvedHost = runSyncCatching { InetAddress.getLocalHost().hostName }.getOrNull()
    val hostName = resolvedHost ?: "unknown-host"
    val pid = ProcessHandle.current().pid()
    return "$hostName:$pid"
}
