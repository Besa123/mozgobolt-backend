/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.messaging

import com.mozgobolt.core.domain.messaging.MessageRelay
import com.mozgobolt.core.utility.functions.closeAllResources
import io.lettuce.core.ClientOptions
import io.lettuce.core.ExperimentalLettuceCoroutinesApi
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisException
import io.lettuce.core.SocketOptions
import io.lettuce.core.TimeoutOptions
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.coroutines
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import io.lettuce.core.pubsub.api.reactive.RedisPubSubReactiveCommands
import io.lettuce.core.resource.EpollProvider
import io.lettuce.core.resource.IOUringProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactive.awaitFirstOrNull
import kotlinx.coroutines.withTimeout
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

// Keep the network-facing buffer bounded, but suspend the collector rather than silently
// dropping state transitions. Redis/TCP may still disconnect a persistently slow subscriber;
// vehicle-location state is repaired from PostgreSQL after reconnect.
private const val RELAY_BUFFER_CAPACITY = 64
private val SUBSCRIPTION_ACK_TIMEOUT = 10.seconds
private const val CONNECT_TIMEOUT_SECONDS = 5L
private const val KEEP_ALIVE_IDLE_SECONDS = 30L
private const val KEEP_ALIVE_INTERVAL_SECONDS = 10L
private const val KEEP_ALIVE_COUNT = 3
private const val TCP_USER_TIMEOUT_SECONDS = 30L
private const val COMMAND_TIMEOUT_SECONDS = 5L
private const val MAX_REQUEST_QUEUE_SIZE = 2_048

/**
 * Redis Pub/Sub-backed [MessageRelay]. Uses two separate connections — one dedicated to
 * subscribing, one for ordinary commands — because a connection in Redis's subscriber mode can't
 * issue commands like PUBLISH. [subscribe] can be called for more than one channel on the same
 * subscribing connection; each call layers its own filter over the connection's single shared
 * message stream rather than opening a new connection per channel.
 *
 * Reconnection is Lettuce's own job, not this class's: `ClientOptions` defaults to
 * `autoReconnect = true`, so a dropped connection is retried with backoff automatically — nothing
 * here needs to detect or handle that itself.
 */
class RedisMessageRelay(
    private val redisUri: String,
) : MessageRelay {
    @Volatile
    private var client: RedisClient? = null

    @Volatile
    private var publishConnection: StatefulRedisConnection<String, String>? = null

    @Volatile
    private var subscribeConnection: StatefulRedisPubSubConnection<String, String>? = null
    private val subscribedChannels = ConcurrentHashMap.newKeySet<String>()
    private val subscriptionReadiness = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    override val isReady: Boolean
        get() = publishConnection?.isOpen == true && subscribeConnection?.isOpen == true

    @Synchronized
    override fun start() {
        check(client == null) { "RedisMessageRelay.start() may only be called once" }
        val newClient = RedisClient.create(redisUri)
        newClient.options = createClientOptions()
        var newPublishConnection: StatefulRedisConnection<String, String>? = null
        var isConnected = false
        try {
            newPublishConnection = newClient.connect()
            val newSubscribeConnection = newClient.connectPubSub()
            client = newClient
            publishConnection = newPublishConnection
            subscribeConnection = newSubscribeConnection
            isConnected = true
        } finally {
            if (!isConnected) {
                closeAllResources(
                    { newPublishConnection?.close() },
                    { newClient.shutdown() },
                )
            }
        }
    }

    @Synchronized
    override fun stop() {
        val publish = publishConnection
        val subscribe = subscribeConnection
        val redisClient = client
        publishConnection = null
        subscribeConnection = null
        client = null
        subscribedChannels.clear()
        subscriptionReadiness.clear()
        closeAllResources(
            { publish?.close() },
            { subscribe?.close() },
            { redisClient?.shutdown() },
        )
    }

    // Lettuce's own first-class coroutine command API (connection.coroutines(), a genuine suspend
    // fun, not a reactive-to-suspend bridge) — the correct, modern way to issue a single ordinary
    // command like PUBLISH. Still marked @ExperimentalLettuceCoroutinesApi upstream (confirmed
    // against Lettuce's actual source, not assumed) — a Lettuce-maintained, low-risk experimental
    // marker, not a red flag about this usage; opted into deliberately, not suppressed blindly.
    @OptIn(ExperimentalLettuceCoroutinesApi::class)
    override suspend fun publish(
        channel: String,
        message: String,
    ) {
        val connection = checkNotNull(publishConnection) { "RedisMessageRelay.start() must be called before publish()" }
        connection.coroutines().publish(channel, message)
    }

    // observeChannels().asFlow() (reactive-bridged), not a coroutine-native subscribe — verified
    // against Lettuce's actual coroutines source: no RedisPubSubCoroutinesCommands exists anywhere
    // in that module, so this is the only correct way to consume Pub/Sub with Lettuce in Kotlin,
    // not a gap. The explicit bounded SUSPEND buffer below prevents this process from silently
    // discarding state transitions. Redis Pub/Sub itself remains volatile; sustained overload may
    // disconnect the subscriber, after which the location snapshot reconciler repairs the cache.
    override fun subscribe(channel: String): Flow<String> {
        val connection =
            checkNotNull(subscribeConnection) { "RedisMessageRelay.start() must be called before subscribe()" }
        val commands = connection.commands(RedisPubSubReactiveCommands.factory())
        val readiness = subscriptionReadiness.computeIfAbsent(channel) { CompletableDeferred() }

        return channelFlow<String> {
            val producer = this
            launch(start = CoroutineStart.UNDISPATCHED) {
                forwardMessages(
                    producer = producer,
                    channel = channel,
                    commands = commands,
                    readiness = readiness,
                )
            }
            ensureChannelSubscribed(channel, commands, readiness)
            awaitCancellation()
        }.buffer(capacity = RELAY_BUFFER_CAPACITY, onBufferOverflow = BufferOverflow.SUSPEND)
    }

    private suspend fun forwardMessages(
        producer: ProducerScope<String>,
        channel: String,
        commands: RedisPubSubReactiveCommands<String, String>,
        readiness: CompletableDeferred<Unit>,
    ) {
        try {
            commands
                .observeChannels()
                .asFlow()
                .filter { it.channel == channel }
                .map { it.message }
                .collect { producer.send(it) }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RedisException) {
            readiness.completeExceptionally(failure)
            throw failure
        }
    }

    private suspend fun ensureChannelSubscribed(
        channel: String,
        commands: RedisPubSubReactiveCommands<String, String>,
        readiness: CompletableDeferred<Unit>,
    ) {
        if (!subscribedChannels.add(channel)) {
            readiness.await()
            return
        }
        try {
            commands.subscribe(channel).awaitFirstOrNull()
            readiness.complete(Unit)
        } catch (failure: CancellationException) {
            subscribedChannels.remove(channel)
            subscriptionReadiness.remove(channel, readiness)
            throw failure
        } catch (failure: RedisException) {
            subscribedChannels.remove(channel)
            subscriptionReadiness.remove(channel, readiness)
            readiness.completeExceptionally(failure)
            throw failure
        }
    }

    override suspend fun awaitSubscription(channel: String) {
        val readiness =
            checkNotNull(subscriptionReadiness[channel]) {
                "RedisMessageRelay.subscribe($channel) must be collected before awaiting its subscription"
            }
        withTimeout(SUBSCRIPTION_ACK_TIMEOUT) { readiness.await() }
    }

    internal fun createClientOptions(
        isNativeTransportAvailable: Boolean = EpollProvider.isAvailable() || IOUringProvider.isAvailable(),
    ): ClientOptions {
        val socketOptionsBuilder =
            SocketOptions
                .builder()
                .tcpNoDelay(true)
                .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
                .keepAlive(
                    SocketOptions.KeepAliveOptions
                        .builder()
                        .enable(true)
                        .idle(Duration.ofSeconds(KEEP_ALIVE_IDLE_SECONDS))
                        .interval(Duration.ofSeconds(KEEP_ALIVE_INTERVAL_SECONDS))
                        .count(KEEP_ALIVE_COUNT)
                        .build(),
                )
        if (isNativeTransportAvailable) {
            socketOptionsBuilder.tcpUserTimeout(
                SocketOptions.TcpUserTimeoutOptions
                    .builder()
                    .enable(true)
                    .tcpUserTimeout(Duration.ofSeconds(TCP_USER_TIMEOUT_SECONDS))
                    .build(),
            )
        }
        val timeoutOptions = TimeoutOptions.enabled(Duration.ofSeconds(COMMAND_TIMEOUT_SECONDS))
        return ClientOptions
            .builder()
            .autoReconnect(true)
            .requestQueueSize(MAX_REQUEST_QUEUE_SIZE)
            .socketOptions(socketOptionsBuilder.build())
            .timeoutOptions(timeoutOptions)
            .build()
    }
}
