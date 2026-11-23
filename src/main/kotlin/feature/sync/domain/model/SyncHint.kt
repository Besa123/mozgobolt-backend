/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.domain.model

/** A wake-up watermark in the durable per-user sync log, not a snapshot of changed entities. */
data class SyncHint(
    val eventId: Long,
    val originDeviceId: String?,
) {
    /** Reports whether this hint originated from [deviceId]. */
    @Suppress("DataClassContainsFunctions")
    fun isOwnAction(deviceId: String?): Boolean = deviceId != null && originDeviceId == deviceId
}
