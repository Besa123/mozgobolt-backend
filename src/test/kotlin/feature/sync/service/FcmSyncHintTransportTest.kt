/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.service

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_EVENT_ID
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_TYPE
import com.mozgobolt.core.domain.push.PushEventType
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallation
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationDeliveryException
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationError
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.sync.domain.model.SyncHint
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FcmSyncHintTransportTest {
    private class RecordingDeviceInstallationService : DeviceInstallationService {
        var sentToUserId: Long? = null
        var sentData: Map<String, String>? = null
        var sendFailure: DeviceInstallationDeliveryException? = null

        override suspend fun registerInstallation(
            userId: Long,
            installationId: String,
            platform: DevicePlatform,
        ): AppResult<DeviceInstallation, DeviceInstallationError> = error("not used")

        override suspend fun unregisterInstallation(
            userId: Long,
            installationId: String,
        ): AppResult<Unit, DeviceInstallationError> = error("not used")

        override suspend fun unregisterInstallationById(
            userId: Long,
            id: Long,
        ): AppResult<Unit, DeviceInstallationError> = error("not used")

        override suspend fun sendPush(
            userId: Long,
            data: Map<String, String>,
        ) {
            sendFailure?.let { throw it }
            sentToUserId = userId
            sentData = data
        }
    }

    @Test
    fun `FCM carries only the sync type and the durable event id to the intended user`() {
        runBlocking {
            val installations = RecordingDeviceInstallationService()
            val transport = FcmSyncHintTransport(installations)

            transport.publish(userId = 42, hint = SyncHint(eventId = 901L, originDeviceId = "private-device-id"))

            assertEquals(42L, installations.sentToUserId)
            assertEquals(
                mapOf(
                    PUSH_DATA_KEY_TYPE to PushEventType.SYNC_CHANGED.name,
                    PUSH_DATA_KEY_EVENT_ID to "901",
                ),
                installations.sentData,
            )
        }
    }

    @Test
    fun `FCM transport propagates aggregate delivery failures for outbox retry`() {
        runBlocking {
            val installations = RecordingDeviceInstallationService()
            val failure = DeviceInstallationDeliveryException(failedInstallationCount = 1)
            installations.sendFailure = failure
            val transport = FcmSyncHintTransport(installations)

            val propagated =
                assertFailsWith<DeviceInstallationDeliveryException> {
                    transport.publish(userId = 42, hint = SyncHint(eventId = 901L, originDeviceId = null))
                }

            assertEquals(failure, propagated)
        }
    }
}
