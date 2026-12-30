/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.ratelimit

import com.mozgobolt.core.domain.security.DpopReplayCache
import com.mozgobolt.core.domain.security.DpopReplayResult
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.core.utility.functions.useAndZero
import io.github.oshai.kotlinlogging.KotlinLogging
import io.lettuce.core.ExperimentalLettuceCoroutinesApi
import io.lettuce.core.RedisException
import io.lettuce.core.SetArgs
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.coroutines
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}
private val REDIS_COMMAND_TIMEOUT = 2.seconds
private val BASE64_URL_ENCODER: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
private const val DPOP_KEY_PREFIX = "mozgobolt:dpop-jti:v1:"
private const val DPOP_HKDF_INFO = "mozgobolt-dpop-jti-v1"
private const val DPOP_HKDF_SALT = "mozgobolt:dpop-jti:v1"
private const val HMAC_ALGORITHM = "HmacSHA256"
private const val HKDF_EXPAND_COUNTER: Byte = 0x01
private const val REPLAY_MARKER_VALUE = "1"
private const val REDIS_OK_REPLY = "OK"
private val DPOP_HKDF_INFO_BYTES = DPOP_HKDF_INFO.toByteArray(StandardCharsets.UTF_8)
private val DPOP_HKDF_SALT_BYTES = DPOP_HKDF_SALT.toByteArray(StandardCharsets.UTF_8)

/**
 * Valkey/Redis-backed atomic [DpopReplayCache] using `SET key "1" NX PX <ttlMs>`.
 * Keys are HMAC-SHA256 digests under an HKDF-derived subkey (`mozgobolt-dpop-jti-v1`) so raw
 * `jti` and `jkt` identifiers are never stored in Redis. Fails closed on store unavailability.
 */
class RedisDpopReplayCache internal constructor(
    private val sharedClient: SharedRedisClient,
    private val isClientOwned: Boolean,
    namespace: String,
    keySecret: String,
) : DpopReplayCache {
    private val namespace =
        namespace.also { require(it.isNotBlank()) { "DPoP replay namespace must not be blank" } }
    private val hmacKeySpec: SecretKeySpec =
        run {
            require(keySecret.isNotBlank()) { "DPoP replay key secret must not be blank" }
            keySecret.toByteArray(StandardCharsets.UTF_8).useAndZero(::deriveHmacKeySpec)
        }

    private val macThreadLocal =
        ThreadLocal.withInitial {
            Mac.getInstance(HMAC_ALGORITHM).apply { init(hmacKeySpec) }
        }

    constructor(
        redisUri: String,
        namespace: String,
        keySecret: String,
    ) : this(
        sharedClient = SharedRedisClient(redisUri, commandTimeout = REDIS_COMMAND_TIMEOUT),
        isClientOwned = true,
        namespace = namespace,
        keySecret = keySecret,
    )

    @Synchronized
    fun start() {
        if (isClientOwned) sharedClient.start()
    }

    @Synchronized
    fun stop() {
        if (isClientOwned) sharedClient.stop()
    }

    override suspend fun markIfFresh(
        jkt: String,
        jti: String,
        ttl: Duration,
    ): DpopReplayResult {
        require(jkt.isNotBlank()) { "DPoP jkt must not be blank" }
        require(jti.isNotBlank()) { "DPoP jti must not be blank" }
        val ttlMillis = ttl.inWholeMilliseconds
        require(ttlMillis > 0L) { "DPoP replay TTL must be at least one millisecond" }

        val redisConnection = sharedClient.commandConnection ?: return DpopReplayResult.StoreUnavailable
        val key = redisKey(jkt, jti)
        return runSuspendCatching {
            withTimeoutOrNull(REDIS_COMMAND_TIMEOUT) {
                setIfAbsent(redisConnection, key, ttlMillis)
            } ?: DpopReplayResult.StoreUnavailable
        }.getOrElse { failure ->
            if (failure is RedisException) {
                logger.warn {
                    "DPoP replay cache Redis operation failed (${failure.javaClass.simpleName})"
                }
            }
            DpopReplayResult.StoreUnavailable
        }
    }

    @OptIn(ExperimentalLettuceCoroutinesApi::class)
    private suspend fun setIfAbsent(
        redisConnection: StatefulRedisConnection<String, String>,
        key: String,
        ttlMillis: Long,
    ): DpopReplayResult {
        val reply =
            redisConnection.coroutines().set(
                key,
                REPLAY_MARKER_VALUE,
                SetArgs.Builder.nx().px(ttlMillis),
            )
        return when (reply) {
            REDIS_OK_REPLY -> DpopReplayResult.Accepted
            null -> DpopReplayResult.Replayed
            else -> DpopReplayResult.StoreUnavailable
        }
    }

    private fun redisKey(
        jkt: String,
        jti: String,
    ): String {
        val identity =
            "$DPOP_HKDF_INFO\u0000$namespace\u0000$jkt\u0000$jti"
                .toByteArray(StandardCharsets.UTF_8)
        val digest = macThreadLocal.get().doFinal(identity)
        return DPOP_KEY_PREFIX + BASE64_URL_ENCODER.encodeToString(digest)
    }
}

private fun deriveHmacKeySpec(masterSecretBytes: ByteArray): SecretKeySpec {
    val extractMac = Mac.getInstance(HMAC_ALGORITHM)
    extractMac.init(SecretKeySpec(DPOP_HKDF_SALT_BYTES, HMAC_ALGORITHM))
    val prk = extractMac.doFinal(masterSecretBytes)
    val derivedKey =
        prk.useAndZero { prkBytes ->
            val expandMac = Mac.getInstance(HMAC_ALGORITHM)
            expandMac.init(SecretKeySpec(prkBytes, HMAC_ALGORITHM))
            expandMac.doFinal(DPOP_HKDF_INFO_BYTES + byteArrayOf(HKDF_EXPAND_COUNTER))
        }
    return derivedKey.useAndZero { SecretKeySpec(it, HMAC_ALGORITHM) }
}
