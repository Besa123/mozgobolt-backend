/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.domain

/** Operational measurements for the auth journey (register, login, refresh, verify, reset). */
interface AuthJourneyMetrics {
    /** Records one completed auth-journey request with its elapsed time and final HTTP status. */
    fun recordAuthRequest(
        elapsedNanos: Long,
        statusCode: Int,
    )
}

/** No-op implementation for disabled metrics and isolated unit tests. */
object NoOpAuthJourneyMetrics : AuthJourneyMetrics {
    override fun recordAuthRequest(
        elapsedNanos: Long,
        statusCode: Int,
    ) = Unit
}
