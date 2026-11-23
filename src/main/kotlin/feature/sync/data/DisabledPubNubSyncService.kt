/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.data

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.sync.domain.PubNubSyncService
import com.mozgobolt.feature.sync.domain.model.PubNubSyncAccess
import com.mozgobolt.feature.sync.domain.model.PubNubSyncError
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget
import com.mozgobolt.feature.sync.domain.model.SyncHint

class DisabledPubNubSyncService : PubNubSyncService {
    override val target: SyncHintDeliveryTarget = SyncHintDeliveryTarget.PUBNUB

    override val enabled: Boolean = false

    override suspend fun publish(
        userId: Long,
        hint: SyncHint,
    ) = Unit

    override suspend fun issueReadAccess(
        userId: Long,
        clientUserId: String,
        ttlMinutes: Int,
    ): AppResult<PubNubSyncAccess, PubNubSyncError> = AppResult.Error(PubNubSyncError.DISABLED)
}
