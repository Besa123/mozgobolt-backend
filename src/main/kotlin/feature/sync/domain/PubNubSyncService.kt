/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.sync.domain.model.PubNubSyncAccess
import com.mozgobolt.feature.sync.domain.model.PubNubSyncError
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget

/** PubNub sync delivery and short-lived, per-session read authorization. */
interface PubNubSyncService :
    SyncHintTransport,
    AutoCloseable {
    override val target: SyncHintDeliveryTarget

    /** Whether PubNub publishing and client access-token issuance are configured. */
    val enabled: Boolean

    /** Issues a read-only token scoped to one user's sync channel and client session. */
    suspend fun issueReadAccess(
        userId: Long,
        clientUserId: String,
        ttlMinutes: Int,
    ): AppResult<PubNubSyncAccess, PubNubSyncError>

    override fun close() {}
}
