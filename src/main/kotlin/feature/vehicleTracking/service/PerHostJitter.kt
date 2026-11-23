/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import java.net.InetAddress
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal fun defaultPerHostJitter(
    maxJitter: Duration,
    hostSeed: String = defaultHostSeed(),
): Duration {
    if (!maxJitter.isFinite() || maxJitter <= Duration.ZERO) return Duration.ZERO
    val maxMillis = maxJitter.inWholeMilliseconds
    if (maxMillis <= 0L) return Duration.ZERO
    val nonNegativeHash = hostSeed.hashCode().toLong() and NON_NEGATIVE_INT_MASK
    return (nonNegativeHash % (maxMillis + 1L)).milliseconds
}

private fun defaultHostSeed(): String {
    val hostName =
        runCatching { InetAddress.getLocalHost().hostName }
            .getOrDefault("unknown-host")
    val pid = ProcessHandle.current().pid()
    return "$hostName:$pid"
}

private const val NON_NEGATIVE_INT_MASK = 0x7fff_ffffL
