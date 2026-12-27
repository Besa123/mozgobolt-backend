/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.ratelimit

import io.lettuce.core.ClientOptions
import io.lettuce.core.SocketOptions
import io.lettuce.core.TimeoutOptions
import io.lettuce.core.resource.EpollProvider
import io.lettuce.core.resource.IOUringProvider
import java.time.Duration as JavaDuration

private const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 2L
private const val DEFAULT_KEEP_ALIVE_IDLE_SECONDS = 30L
private const val DEFAULT_KEEP_ALIVE_INTERVAL_SECONDS = 10L
private const val DEFAULT_KEEP_ALIVE_COUNT = 3
private const val DEFAULT_TCP_USER_TIMEOUT_SECONDS = 30L
private const val DEFAULT_MAX_REQUEST_QUEUE_SIZE = 2_048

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
