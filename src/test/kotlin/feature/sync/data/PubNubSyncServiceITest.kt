/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.data

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.resilience.ExternalServiceResiliencePolicies
import com.mozgobolt.feature.sync.domain.model.PubNubSyncAccess
import com.mozgobolt.feature.sync.domain.model.PubNubSyncError
import com.mozgobolt.feature.sync.domain.model.SyncHint
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PubNubSyncServiceITest {
    private class RecordingPubNubSyncClient : PubNubSyncClient {
        data class PublishCall(
            val channel: String,
            val message: Map<String, String>,
        )

        data class GrantCall(
            val channel: String,
            val authorizedUserId: String,
            val ttlMinutes: Int,
        )

        var publishCall: PublishCall? = null
        var grantCall: GrantCall? = null

        override suspend fun publish(
            channel: String,
            message: Map<String, String>,
        ) {
            publishCall = PublishCall(channel, message)
        }

        override suspend fun grantReadToken(
            channel: String,
            authorizedUserId: String,
            ttlMinutes: Int,
        ): String {
            grantCall = GrantCall(channel, authorizedUserId, ttlMinutes)
            return "access-token"
        }

        override fun close() = Unit
    }

    private fun service(client: RecordingPubNubSyncClient) =
        PubNubSyncServiceI(
            config =
                AppConfig.PubNub(
                    enabled = true,
                    publishKey = "publish-key",
                    subscribeKey = "subscribe-key",
                    secretKey = "server-only-secret",
                ),
            client = client,
            resilience = ExternalServiceResiliencePolicies.create().pubNub,
        )

    @Test
    fun `publish sends the same event id without entity or device details`() {
        runBlocking {
            val client = RecordingPubNubSyncClient()

            service(client).publish(userId = 42, hint = SyncHint(eventId = 901L, originDeviceId = "device-A"))

            val call = checkNotNull(client.publishCall)
            assertEquals(mapOf("type" to "SYNC_CHANGED", "eventId" to "901"), call.message)
            assertOpaqueChannel(call.channel)
        }
    }

    @Test
    fun `read token is scoped to one user's channel and an opaque HMAC client identity`() {
        runBlocking {
            val client = RecordingPubNubSyncClient()

            val result = service(client).issueReadAccess(userId = 42, clientUserId = "session-family", ttlMinutes = 5)

            val access = assertIs<AppResult.Success<PubNubSyncAccess>>(result).data
            val grantCall = checkNotNull(client.grantCall)
            assertOpaqueClientUserId(grantCall.authorizedUserId)
            assertTrue(grantCall.authorizedUserId != "session-family")
            assertEquals(5, grantCall.ttlMinutes)
            assertOpaqueChannel(grantCall.channel)
            assertEquals("subscribe-key", access.subscribeKey)
            assertEquals(grantCall.authorizedUserId, access.userId)
            assertEquals(grantCall.channel, access.channel)
            assertEquals("access-token", access.token)
            assertEquals(5, access.ttlMinutes)
        }
    }

    @Test
    fun `disabled service reports a typed error instead of returning an empty token`() {
        runBlocking {
            val result =
                DisabledPubNubSyncService().issueReadAccess(
                    userId = 42,
                    clientUserId = "session-family",
                    ttlMinutes = 5,
                )

            assertEquals(AppResult.Error(PubNubSyncError.DISABLED), result)
        }
    }

    private fun assertOpaqueChannel(channel: String) {
        assertTrue(Regex("""^sync-[0-9a-f]{32}$""").matches(channel))
    }

    private fun assertOpaqueClientUserId(userId: String) {
        assertTrue(Regex("""^client-[0-9a-f]{32}$""").matches(userId))
    }
}
