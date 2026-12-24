/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.data

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_EVENT_ID
import com.mozgobolt.core.domain.push.PUSH_DATA_KEY_TYPE
import com.mozgobolt.core.domain.push.PushEventType
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.resilience.ResiliencePolicy
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.sync.domain.PubNubSyncService
import com.mozgobolt.feature.sync.domain.model.PubNubSyncAccess
import com.mozgobolt.feature.sync.domain.model.PubNubSyncError
import com.mozgobolt.feature.sync.domain.model.SyncHint
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget
import io.github.oshai.kotlinlogging.KotlinLogging
import java.nio.charset.StandardCharsets
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private val logger = KotlinLogging.logger {}

private const val SYNC_CHANNEL_PREFIX = "sync-"
private const val SYNC_CLIENT_PREFIX = "client-"
private const val SYNC_CLIENT_DOMAIN = "mozgobolt:pubnub-client-id:v1:"
private const val SYNC_CHANNEL_HASH_BYTES = 16
private const val HMAC_SHA_256 = "HmacSHA256"

class PubNubSyncServiceI(
    private val config: AppConfig.PubNub,
    private val client: PubNubSyncClient,
    private val resilience: ResiliencePolicy,
) : PubNubSyncService {
    override val target: SyncHintDeliveryTarget = SyncHintDeliveryTarget.PUBNUB

    override val enabled: Boolean = true

    override suspend fun publish(
        userId: Long,
        hint: SyncHint,
    ) {
        resilience.execute {
            client.publish(
                channel = syncChannelName(userId, config.secretKey),
                message =
                    mapOf(
                        PUSH_DATA_KEY_TYPE to PushEventType.SYNC_CHANGED.name,
                        PUSH_DATA_KEY_EVENT_ID to hint.eventId.toString(),
                    ),
            )
        }
    }

    override suspend fun issueReadAccess(
        userId: Long,
        clientUserId: String,
        ttlMinutes: Int,
    ): AppResult<PubNubSyncAccess, PubNubSyncError> {
        if (ttlMinutes < 1) return AppResult.Error(PubNubSyncError.TOKEN_UNAVAILABLE)

        return runSuspendCatching {
            val channel = syncChannelName(userId, config.secretKey)
            val opaqueClientUserId = syncClientUserId(clientUserId, config.secretKey)
            val token =
                resilience.execute {
                    client.grantReadToken(
                        channel = channel,
                        authorizedUserId = opaqueClientUserId,
                        ttlMinutes = ttlMinutes,
                    )
                }
            PubNubSyncAccess(
                subscribeKey = config.subscribeKey,
                userId = opaqueClientUserId,
                channel = channel,
                token = token,
                ttlMinutes = ttlMinutes,
            )
        }.fold(
            onSuccess = { AppResult.Success(it) },
            onError = { failure ->
                logger.warn {
                    "PubNub sync access-token request failed (${failure.javaClass.simpleName})"
                }
                AppResult.Error(PubNubSyncError.TOKEN_UNAVAILABLE)
            },
        )
    }
}

// Opaque channel names prevent easy user-id enumeration if PubNub Access Manager is misconfigured.
private fun syncChannelName(
    userId: Long,
    secretKey: String,
): String = "$SYNC_CHANNEL_PREFIX${hmacHex16(secretKey, userId.toString())}"

private fun syncClientUserId(
    familyId: String,
    secretKey: String,
): String = "$SYNC_CLIENT_PREFIX${hmacHex16(secretKey, "$SYNC_CLIENT_DOMAIN$familyId")}"

private fun hmacHex16(
    secretKey: String,
    input: String,
): String {
    val mac = Mac.getInstance(HMAC_SHA_256)
    mac.init(SecretKeySpec(secretKey.toByteArray(StandardCharsets.UTF_8), HMAC_SHA_256))
    return HexFormat
        .of()
        .formatHex(mac.doFinal(input.toByteArray(StandardCharsets.UTF_8)), 0, SYNC_CHANNEL_HASH_BYTES)
}
