/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.ratelimit

import com.mozgobolt.core.modules.plugin.SseConnectionLeaseStore
import com.mozgobolt.core.modules.plugin.SseLeaseAcquireResult
import com.mozgobolt.core.modules.plugin.SseLeaseRequest
import com.mozgobolt.core.utility.functions.closeAllResources
import com.mozgobolt.core.utility.functions.runSuspendCatching
import io.github.oshai.kotlinlogging.KotlinLogging
import io.lettuce.core.ClientOptions
import io.lettuce.core.ExperimentalLettuceCoroutinesApi
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisException
import io.lettuce.core.RedisNoScriptException
import io.lettuce.core.RedisURI
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.SocketOptions
import io.lettuce.core.TimeoutOptions
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.coroutines
import io.lettuce.core.api.coroutines.RedisCoroutinesCommands
import io.lettuce.core.resource.EpollProvider
import io.lettuce.core.resource.IOUringProvider
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import java.time.Duration as JavaDuration

private val logger = KotlinLogging.logger {}
private val REDIS_COMMAND_TIMEOUT = 2.seconds
private const val CONNECT_TIMEOUT_SECONDS = 2L
private const val KEEP_ALIVE_IDLE_SECONDS = 30L
private const val KEEP_ALIVE_INTERVAL_SECONDS = 10L
private const val KEEP_ALIVE_COUNT = 3
private const val TCP_USER_TIMEOUT_SECONDS = 30L
private const val MAX_REQUEST_QUEUE_SIZE = 2_048
private val BASE64_URL_ENCODER: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
private const val SSE_LEASE_KEY_PREFIX = "mozgobolt:sse-leases:v1:"
private const val SSE_LEASE_KEY_CONTEXT = "mozgobolt:sse-leases:v1"
private const val RELEASE_LEASE_MARKER = "release"

private data class CachedLuaScript(
    val source: String,
    val sha: AtomicReference<String?> = AtomicReference(null),
)

private const val ACQUIRE_LEASE_SCRIPT =
    """
    local maxUser = tonumber(ARGV[1])
    local maxIp = tonumber(ARGV[2])
    local ttlMs = tonumber(ARGV[3])
    local leaseId = ARGV[4]
    if maxUser <= 0 or maxIp <= 0 or ttlMs <= 0 then
        return 0
    end
    local time = redis.call('TIME')
    local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
    redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
    redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
    if redis.call('ZCARD', KEYS[1]) >= maxUser then
        return 0
    end
    if redis.call('ZCARD', KEYS[2]) >= maxIp then
        return 0
    end
    local expiresAt = now + ttlMs
    redis.call('ZADD', KEYS[1], expiresAt, leaseId)
    redis.call('PEXPIRE', KEYS[1], ttlMs)
    redis.call('ZADD', KEYS[2], expiresAt, leaseId)
    redis.call('PEXPIRE', KEYS[2], ttlMs)
    return 1
    """

private const val RENEW_LEASE_SCRIPT =
    """
    local ttlMs = tonumber(ARGV[1])
    local leaseId = ARGV[2]
    if ttlMs <= 0 then
        return 0
    end
    local time = redis.call('TIME')
    local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)
    redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
    redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
    if not redis.call('ZSCORE', KEYS[1], leaseId) or not redis.call('ZSCORE', KEYS[2], leaseId) then
        return 0
    end
    local expiresAt = now + ttlMs
    redis.call('ZADD', KEYS[1], expiresAt, leaseId)
    redis.call('PEXPIRE', KEYS[1], ttlMs)
    redis.call('ZADD', KEYS[2], expiresAt, leaseId)
    redis.call('PEXPIRE', KEYS[2], ttlMs)
    return 1
    """

private const val RELEASE_LEASE_SCRIPT =
    """
    local leaseId = ARGV[1]
    redis.call('ZREM', KEYS[1], leaseId)
    redis.call('ZREM', KEYS[2], leaseId)
    return 1
    """

/**
 * Valkey/Redis-backed atomic TTL-lease store for [SseConnectionLeaseStore]. Uses ZSET expiry
 * timestamps driven by Redis `TIME` so crashed replicas expire stale leases automatically while
 * live streams renew periodically.
 */
class RedisSseConnectionLeaseStore(
    redisUri: String,
    namespace: String,
    keySecret: String,
) : SseConnectionLeaseStore {
    private val redisUri =
        RedisURI
            .create(redisUri)
            .apply { timeout = JavaDuration.ofMillis(REDIS_COMMAND_TIMEOUT.inWholeMilliseconds) }
    private val namespace = namespace.takeIf(String::isNotBlank) ?: error("SSE lease namespace must not be blank")
    private val key =
        keySecret.takeIf(String::isNotBlank)?.let {
            SecretKeySpec(it.toByteArray(StandardCharsets.UTF_8), "HmacSHA256")
        } ?: error("SSE lease key secret must not be blank")

    private val macThreadLocal =
        ThreadLocal.withInitial {
            Mac.getInstance("HmacSHA256").apply { init(key) }
        }

    @Volatile
    private var client: RedisClient? = null

    @Volatile
    private var connection: StatefulRedisConnection<String, String>? = null

    private val acquireScript = CachedLuaScript(ACQUIRE_LEASE_SCRIPT)
    private val renewScript = CachedLuaScript(RENEW_LEASE_SCRIPT)
    private val releaseScript = CachedLuaScript(RELEASE_LEASE_SCRIPT)

    @Synchronized
    fun start() {
        check(client == null) { "RedisSseConnectionLeaseStore.start() may only be called once" }
        val newClient = RedisClient.create(redisUri)
        newClient.options = createClientOptions()
        var isConnected = false
        try {
            val newConnection = newClient.connect()
            client = newClient
            connection = newConnection
            isConnected = true
        } finally {
            if (!isConnected) newClient.shutdown()
        }
    }

    @Synchronized
    fun stop() {
        val redisConnection = connection
        val redisClient = client
        connection = null
        client = null
        acquireScript.sha.set(null)
        renewScript.sha.set(null)
        releaseScript.sha.set(null)
        closeAllResources(
            { redisConnection?.close() },
            { redisClient?.shutdown() },
        )
    }

    @Suppress("GroovyScriptInjection")
    @OptIn(ExperimentalLettuceCoroutinesApi::class)
    override suspend fun tryAcquire(request: SseLeaseRequest): SseLeaseAcquireResult {
        val keys = arrayOf(redisKey("user", request.userId.toString()), redisKey("ip", request.sourceIpKey))
        val ttlMillis = request.ttl.inWholeMilliseconds.coerceAtLeast(1L)
        val ttlMs = ttlMillis.toString()
        val maxUser = request.maxPerUser.toString()
        val maxIp = request.maxPerIp.toString()
        val result =
            runRedisScript(
                cachedScript = acquireScript,
                evalBySha = { commands, sha ->
                    commands.evalsha<Long>(sha, ScriptOutputType.INTEGER, keys, maxUser, maxIp, ttlMs, request.leaseId)
                },
                evalBySource = { commands, source ->
                    commands.eval<Long>(source, ScriptOutputType.INTEGER, keys, maxUser, maxIp, ttlMs, request.leaseId)
                },
            )
        return when (result) {
            1L -> SseLeaseAcquireResult.Acquired
            0L -> SseLeaseAcquireResult.LimitExceeded
            else -> SseLeaseAcquireResult.StoreUnavailable
        }
    }

    @Suppress("GroovyScriptInjection")
    @OptIn(ExperimentalLettuceCoroutinesApi::class)
    override suspend fun renew(
        leaseId: String,
        userId: Long,
        sourceIpKey: String,
        ttl: Duration,
    ): Boolean {
        val keys = arrayOf(redisKey("user", userId.toString()), redisKey("ip", sourceIpKey))
        val ttlMs = ttl.inWholeMilliseconds.coerceAtLeast(1L).toString()
        return runSuspendCatching {
            val result =
                runRedisScript(
                    cachedScript = renewScript,
                    evalBySha = { commands, sha ->
                        commands.evalsha<Long>(sha, ScriptOutputType.INTEGER, keys, ttlMs, leaseId)
                    },
                    evalBySource = { commands, source ->
                        commands.eval<Long>(source, ScriptOutputType.INTEGER, keys, ttlMs, leaseId)
                    },
                )
            result == 1L
        }.getOrElse { failure ->
            logger.warn { "Failed to renew SSE connection lease (${failure.javaClass.simpleName})" }
            false
        }
    }

    @Suppress("GroovyScriptInjection")
    @OptIn(ExperimentalLettuceCoroutinesApi::class)
    override suspend fun release(
        leaseId: String,
        userId: Long,
        sourceIpKey: String,
    ) {
        val keys = arrayOf(redisKey("user", userId.toString()), redisKey("ip", sourceIpKey))
        runSuspendCatching {
            runRedisScript(
                cachedScript = releaseScript,
                evalBySha = { commands, sha ->
                    commands.evalsha<Long>(sha, ScriptOutputType.INTEGER, keys, leaseId, RELEASE_LEASE_MARKER)
                },
                evalBySource = { commands, source ->
                    commands.eval<Long>(source, ScriptOutputType.INTEGER, keys, leaseId, RELEASE_LEASE_MARKER)
                },
            )
        }.onError { failure ->
            logger.warn { "Failed to release SSE connection lease (${failure.javaClass.simpleName})" }
        }
    }

    @OptIn(ExperimentalLettuceCoroutinesApi::class)
    private suspend fun runRedisScript(
        cachedScript: CachedLuaScript,
        evalBySha: suspend (RedisCoroutinesCommands<String, String>, String) -> Long?,
        evalBySource: suspend (RedisCoroutinesCommands<String, String>, String) -> Long?,
    ): Long? {
        val redisConnection = connection ?: return null
        return runSuspendCatching {
            withTimeoutOrNull(REDIS_COMMAND_TIMEOUT) {
                evalIntegerScript(
                    commands = redisConnection.coroutines(),
                    cachedScript = cachedScript,
                    evalBySha = evalBySha,
                    evalBySource = evalBySource,
                )
            }
        }.getOrElse { failure ->
            if (failure is RedisException) {
                logger.warn { "SSE lease Redis operation failed (${failure.javaClass.simpleName})" }
            }
            null
        }
    }

    @OptIn(ExperimentalLettuceCoroutinesApi::class)
    private suspend fun evalIntegerScript(
        commands: RedisCoroutinesCommands<String, String>,
        cachedScript: CachedLuaScript,
        evalBySha: suspend (RedisCoroutinesCommands<String, String>, String) -> Long?,
        evalBySource: suspend (RedisCoroutinesCommands<String, String>, String) -> Long?,
    ): Long? {
        val sha = cachedScript.sha.get()
        if (sha != null) {
            try {
                return evalBySha(commands, sha)
            } catch (_: RedisNoScriptException) {
                cachedScript.sha.set(null)
            }
        }
        val loadedSha = commands.scriptLoad(cachedScript.source)
        if (loadedSha != null) cachedScript.sha.set(loadedSha)
        return evalBySource(commands, cachedScript.source)
    }

    private fun redisKey(
        scope: String,
        subject: String,
    ): String {
        val identity =
            "$SSE_LEASE_KEY_CONTEXT\u0000$namespace\u0000$scope\u0000$subject"
                .toByteArray(StandardCharsets.UTF_8)
        val digest = macThreadLocal.get().doFinal(identity)
        return SSE_LEASE_KEY_PREFIX + BASE64_URL_ENCODER.encodeToString(digest)
    }

    private fun createClientOptions(
        isNativeTransportAvailable: Boolean = EpollProvider.isAvailable() || IOUringProvider.isAvailable(),
    ): ClientOptions {
        val socketOptionsBuilder =
            SocketOptions
                .builder()
                .tcpNoDelay(true)
                .connectTimeout(JavaDuration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                .keepAlive(
                    SocketOptions.KeepAliveOptions
                        .builder()
                        .enable(true)
                        .idle(JavaDuration.ofSeconds(KEEP_ALIVE_IDLE_SECONDS))
                        .interval(JavaDuration.ofSeconds(KEEP_ALIVE_INTERVAL_SECONDS))
                        .count(KEEP_ALIVE_COUNT)
                        .build(),
                )
        if (isNativeTransportAvailable) {
            socketOptionsBuilder.tcpUserTimeout(
                SocketOptions.TcpUserTimeoutOptions
                    .builder()
                    .enable(true)
                    .tcpUserTimeout(JavaDuration.ofSeconds(TCP_USER_TIMEOUT_SECONDS))
                    .build(),
            )
        }
        val timeoutOptions = TimeoutOptions.enabled(JavaDuration.ofMillis(REDIS_COMMAND_TIMEOUT.inWholeMilliseconds))
        return ClientOptions
            .builder()
            .autoReconnect(true)
            .requestQueueSize(MAX_REQUEST_QUEUE_SIZE)
            .socketOptions(socketOptionsBuilder.build())
            .timeoutOptions(timeoutOptions)
            .build()
    }
}
