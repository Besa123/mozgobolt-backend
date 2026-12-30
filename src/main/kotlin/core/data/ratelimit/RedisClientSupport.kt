/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.ratelimit

import com.mozgobolt.core.utility.functions.closeAllResources
import com.mozgobolt.core.utility.functions.runWithFailureCleanup
import io.lettuce.core.ClientOptions
import io.lettuce.core.ExperimentalLettuceCoroutinesApi
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisNoScriptException
import io.lettuce.core.RedisURI
import io.lettuce.core.SocketOptions
import io.lettuce.core.TimeoutOptions
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.coroutines.RedisCoroutinesCommands
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import io.lettuce.core.resource.EpollProvider
import io.lettuce.core.resource.IOUringProvider
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import java.time.Duration as JavaDuration

private const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 2L
private const val DEFAULT_KEEP_ALIVE_IDLE_SECONDS = 30L
private const val DEFAULT_KEEP_ALIVE_INTERVAL_SECONDS = 10L
private const val DEFAULT_KEEP_ALIVE_COUNT = 3
private const val DEFAULT_TCP_USER_TIMEOUT_SECONDS = 30L
private const val DEFAULT_MAX_REQUEST_QUEUE_SIZE = 2_048
private val DEFAULT_COMMAND_TIMEOUT = 2.seconds

/** Cached Lua script source paired with its server-loaded SHA-1 digest. */
internal data class CachedLuaScript(
    val source: String,
    val sha: AtomicReference<String?> = AtomicReference(null),
)

/**
 * Evaluates [cachedScript] via `EVALSHA`, transparently reloading on `NOSCRIPT` (e.g. after a
 * Redis restart or `SCRIPT FLUSH`) and falling back to `EVAL`.
 */
@OptIn(ExperimentalLettuceCoroutinesApi::class)
internal suspend fun <R> evalCachedLuaScript(
    commands: RedisCoroutinesCommands<String, String>,
    cachedScript: CachedLuaScript,
    evalBySha: suspend (RedisCoroutinesCommands<String, String>, String) -> R?,
    evalBySource: suspend (RedisCoroutinesCommands<String, String>, String) -> R?,
): R? {
    val sha = cachedScript.sha.get()
    if (sha != null) {
        try {
            return evalBySha(commands, sha)
        } catch (_: RedisNoScriptException) {
            cachedScript.sha.set(null)
        }
    }
    val loadedSha = commands.scriptLoad(cachedScript.source)
    if (loadedSha != null) {
        cachedScript.sha.set(loadedSha)
    }
    return evalBySource(commands, cachedScript.source)
}

/**
 * Owns one Lettuce [RedisClient] (single Netty I/O & computation thread pool) and one multiplexed
 * command connection shared across rate limiting, SSE leases, DPoP replay checks, and Pub/Sub
 * publishing, avoiding per-feature client pools and redundant TCP connections.
 */
internal class SharedRedisClient(
    redisUri: String,
    commandTimeout: Duration = DEFAULT_COMMAND_TIMEOUT,
    private val connectTimeoutSeconds: Long = DEFAULT_CONNECT_TIMEOUT_SECONDS,
) {
    private val commandTimeoutJava = JavaDuration.ofMillis(commandTimeout.inWholeMilliseconds)
    private val parsedUri = RedisURI.create(redisUri).apply { timeout = commandTimeoutJava }

    @Volatile
    private var client: RedisClient? = null

    @Volatile
    private var connection: StatefulRedisConnection<String, String>? = null

    val commandConnection: StatefulRedisConnection<String, String>?
        get() = connection

    @Synchronized
    fun start() {
        check(client == null) { "SharedRedisClient.start() may only be called once" }
        val newClient =
            RedisClient.create(parsedUri).apply {
                options =
                    buildRedisClientOptions(
                        commandTimeout = commandTimeoutJava,
                        connectTimeoutSeconds = connectTimeoutSeconds,
                    )
            }
        runWithFailureCleanup(onFailure = newClient::shutdown) {
            val newConnection = newClient.connect()
            client = newClient
            connection = newConnection
        }
    }

    /** Opens a dedicated Pub/Sub connection sharing this client's Netty event-loop pool. */
    @Synchronized
    fun connectPubSub(): StatefulRedisPubSubConnection<String, String> {
        val activeClient = checkNotNull(client) { "SharedRedisClient.start() must be called before connectPubSub()" }
        return activeClient.connectPubSub()
    }

    @Synchronized
    fun stop() {
        val activeConnection = connection
        val activeClient = client
        connection = null
        client = null
        closeAllResources(
            { activeConnection?.close() },
            { activeClient?.shutdown() },
        )
    }
}

internal fun buildRedisClientOptions(
    commandTimeout: JavaDuration,
    connectTimeoutSeconds: Long = DEFAULT_CONNECT_TIMEOUT_SECONDS,
    maxRequestQueueSize: Int = DEFAULT_MAX_REQUEST_QUEUE_SIZE,
    isNativeTransportAvailable: Boolean = EpollProvider.isAvailable() || IOUringProvider.isAvailable(),
): ClientOptions {
    val socketOptionsBuilder =
        SocketOptions
            .builder()
            .tcpNoDelay(true)
            .connectTimeout(JavaDuration.ofSeconds(connectTimeoutSeconds))
            .keepAlive(
                SocketOptions.KeepAliveOptions
                    .builder()
                    .enable(true)
                    .idle(JavaDuration.ofSeconds(DEFAULT_KEEP_ALIVE_IDLE_SECONDS))
                    .interval(JavaDuration.ofSeconds(DEFAULT_KEEP_ALIVE_INTERVAL_SECONDS))
                    .count(DEFAULT_KEEP_ALIVE_COUNT)
                    .build(),
            )
    if (isNativeTransportAvailable) {
        socketOptionsBuilder.tcpUserTimeout(
            SocketOptions.TcpUserTimeoutOptions
                .builder()
                .enable(true)
                .tcpUserTimeout(JavaDuration.ofSeconds(DEFAULT_TCP_USER_TIMEOUT_SECONDS))
                .build(),
        )
    }
    return ClientOptions
        .builder()
        .autoReconnect(true)
        .requestQueueSize(maxRequestQueueSize)
        .socketOptions(socketOptionsBuilder.build())
        .timeoutOptions(TimeoutOptions.enabled(commandTimeout))
        .build()
}
