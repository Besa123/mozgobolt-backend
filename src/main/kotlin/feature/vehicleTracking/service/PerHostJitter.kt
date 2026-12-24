/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.utility.defaultHostSeed
import com.mozgobolt.core.utility.defaultPerHostJitter
import kotlin.time.Duration

internal fun defaultPerHostJitter(
    maxJitter: Duration,
    hostSeed: String = defaultHostSeed(),
): Duration = com.mozgobolt.core.utility.defaultPerHostJitter(maxJitter = maxJitter, hostSeed = hostSeed)
