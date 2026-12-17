/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.service

import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_EVENT_ID
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_TYPE
import com.mozgobolt.core.domain.push.PushEventType
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.sync.domain.SyncHintTransport
import com.mozgobolt.feature.sync.domain.model.SyncHint
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget

class FcmSyncHintTransport(
    private val deviceInstallationService: DeviceInstallationService,
) : SyncHintTransport {
    override val target: SyncHintDeliveryTarget = SyncHintDeliveryTarget.FCM

    override suspend fun publish(
        userId: Long,
        hint: SyncHint,
    ) {
        deviceInstallationService.sendPushOnce(
            userId = userId,
            data =
                mapOf(
                    PUSH_DATA_KEY_TYPE to PushEventType.SYNC_CHANGED.name,
                    PUSH_DATA_KEY_EVENT_ID to hint.eventId.toString(),
                ),
        )
    }
}
