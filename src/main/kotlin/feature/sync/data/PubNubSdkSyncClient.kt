/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.data

import com.mozgobolt.core.modules.AppConfig
import com.pubnub.api.PubNub
import com.pubnub.api.UserId
import com.pubnub.api.models.consumer.PNPublishResult
import com.pubnub.api.models.consumer.access_manager.v3.ChannelGrant
import com.pubnub.api.v2.PNConfiguration
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.util.UUID

private const val PUBNUB_CONNECT_TIMEOUT_SECONDS = 1
private const val PUBNUB_NON_SUBSCRIBE_READ_TIMEOUT_SECONDS = 2

class PubNubSdkSyncClient(
    private val pubNub: PubNub,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : PubNubSyncClient {
    override suspend fun publish(
        channel: String,
        message: Map<String, String>,
    ) {
        runInterruptible<PNPublishResult>(ioDispatcher) {
            pubNub.channel(channel).publish(message = message, shouldStore = false).sync()
        }
    }

    override suspend fun grantReadToken(
        channel: String,
        authorizedUserId: String,
        ttlMinutes: Int,
    ): String =
        runInterruptible(ioDispatcher) {
            pubNub
                .grantToken(
                    ttl = ttlMinutes,
                    authorizedUserId = UserId(authorizedUserId),
                    grants = listOf(ChannelGrant.name(name = channel, read = true)),
                ).sync()
                .token
        }

    override fun close() {
        pubNub.destroy()
    }

    companion object {
        fun create(
            config: AppConfig.PubNub,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): PubNubSdkSyncClient {
            val sdkConfig =
                PNConfiguration
                    .builder(UserId("mozgobolt-backend-${UUID.randomUUID()}"), config.subscribeKey)
                    .apply {
                        publishKey = config.publishKey
                        secretKey = config.secretKey
                        secure = true
                        connectTimeout = PUBNUB_CONNECT_TIMEOUT_SECONDS
                        nonSubscribeReadTimeout = PUBNUB_NON_SUBSCRIBE_READ_TIMEOUT_SECONDS
                    }.build()

            return PubNubSdkSyncClient(PubNub.create(sdkConfig), ioDispatcher)
        }
    }
}
