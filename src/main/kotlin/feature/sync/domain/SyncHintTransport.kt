/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.domain

import com.mozgobolt.feature.sync.domain.model.SyncHint
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget

/** Delivers a non-authoritative sync hint through one external transport. */
interface SyncHintTransport {
    /** Identifies which configured outbox destination this transport handles. */
    val target: SyncHintDeliveryTarget

    /** Sends a transient hint for [userId] without adding entity data. */
    suspend fun publish(
        userId: Long,
        hint: SyncHint,
    )
}
