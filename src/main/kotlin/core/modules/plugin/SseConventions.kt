/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.di.APP_LIFECYCLE_ATTRIBUTE
import com.mozgobolt.core.di.ApplicationLifecycleState
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.runSuspendCatching
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.isHandled
import io.ktor.server.request.httpVersion
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.intercept
import io.ktor.server.routing.method
import io.ktor.server.sse.SSE
import io.ktor.server.sse.SSEServerContent
import io.ktor.server.sse.ServerSSESession
import io.ktor.sse.ServerSentEvent
import io.ktor.utils.io.ByteWriteChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.response.respond as respondServerContent

const val MAX_CONCURRENT_SSE_PER_USER = 6
const val MAX_CONCURRENT_SSE_TOTAL = 10_000

/**
 * Tracks active SSE streams per user and globally so a single client cannot exhaust heap/locks
 * by opening thousands of concurrent SSE connections.
 */
class SseConnectionLimiter(
    private val maxPerUser: Int = MAX_CONCURRENT_SSE_PER_USER,
    private val maxTotal: Int = MAX_CONCURRENT_SSE_TOTAL,
) {
    private val totalActive = AtomicInteger(0)
    private val perUserActive = ConcurrentHashMap<Long, Int>()

    fun tryAcquire(userId: Long): Boolean {
        while (true) {
            val currentTotal = totalActive.get()
            if (currentTotal >= maxTotal) return false
            if (totalActive.compareAndSet(currentTotal, currentTotal + 1)) break
        }
        var wasAcquired = false
        perUserActive.compute(userId) { _, current ->
            val count = current ?: 0
            if (count >= maxPerUser) {
                current
            } else {
                wasAcquired = true
                count + 1
            }
        }
        if (!wasAcquired) {
            decrementTotalSafely()
        }
        return wasAcquired
    }

    fun release(userId: Long) {
        var wasReleased = false
        perUserActive.compute(userId) { _, current ->
            when {
                current == null || current <= 0 -> {
                    null
                }

                current == 1 -> {
                    wasReleased = true
                    null
                }

                else -> {
                    wasReleased = true
                    current - 1
                }
            }
        }
        if (wasReleased) {
            decrementTotalSafely()
        }
    }

    private fun decrementTotalSafely() {
        while (true) {
            val current = totalActive.get()
            if (current <= 0) return
            if (totalActive.compareAndSet(current, current - 1)) return
        }
    }
}

/**
 * Declares a GET-only SSE route that owns its complete proxy- and cache-safe response headers.
 * Mirrors Ktor's non-serializing `processSSE` route setup, but sets the combined `Cache-Control`
 * value before responding so `DefaultHeaders` does not append its own default.
 */
fun Route.sseWithConventions(handler: suspend ServerSSESession.() -> Unit) {
    sseContentWithConventions { call, lifecycle ->
        SSEServerContent(call) {
            if (lifecycle == null) handler() else runSseUntilDrain(this, lifecycle, handler)
        }
    }
}

internal fun Route.guardedSseWithConventions(handler: suspend GuardedSseSession.() -> Unit) {
    sseContentWithConventions { call, lifecycle ->
        object : OutgoingContent.WriteChannelContent() {
            override val contentType = ContentType.Text.EventStream

            override suspend fun writeTo(channel: ByteWriteChannel) {
                coroutineScope {
                    val session = GuardedSseSession(channel, call, coroutineContext)
                    val heartbeat =
                        launch {
                            while (true) {
                                session.send(ServerSentEvent(comments = "heartbeat"))
                                delay(SSE_HEARTBEAT_PERIOD)
                            }
                        }
                    try {
                        if (lifecycle == null) {
                            session.handler()
                        } else {
                            runSseUntilDrain(session, lifecycle) { session.handler() }
                        }
                    } finally {
                        heartbeat.cancel()
                    }
                }
            }
        }
    }
}

private fun Route.sseContentWithConventions(
    createContent: (ApplicationCall, ApplicationLifecycleState?) -> OutgoingContent.WriteChannelContent,
) {
    method(HttpMethod.Get) {
        plugin(SSE)
        handle {
            call.response.header(HttpHeaders.ContentType, ContentType.Text.EventStream.toString())
            call.response.header(HttpHeaders.CacheControl, SSE_VALUE_CACHE_CONTROL)
            if (call.request.httpVersion.startsWith("HTTP/1.")) {
                call.response.header(HttpHeaders.Connection, "keep-alive")
            }
            call.response.header(SSE_HEADER_ACCEL_BUFFERING, SSE_VALUE_ACCEL_BUFFERING)
            val lifecycle = call.application.attributes.getOrNull(APP_LIFECYCLE_ATTRIBUTE)
            call.respondServerContent(createContent(call, lifecycle))
        }
    }
}

private val DRAIN_RECONNECT_TIMEOUT = 2.seconds

private suspend fun runSseUntilDrain(
    session: ServerSSESession,
    lifecycle: ApplicationLifecycleState,
    handler: suspend ServerSSESession.() -> Unit,
) {
    if (lifecycle.isDraining) {
        sendDrainReconnectBestEffort(session)
        return
    }
    coroutineScope {
        val sessionJob = launch { session.handler() }
        val drainWatcher =
            launch {
                lifecycle.drainingFlow.first { it }
                try {
                    withTimeoutOrNull(DRAIN_RECONNECT_TIMEOUT) {
                        sendDrainReconnectBestEffort(session)
                    }
                } finally {
                    sessionJob.cancel()
                }
            }
        try {
            sessionJob.join()
        } finally {
            drainWatcher.cancel()
        }
    }
}

private suspend fun sendDrainReconnectBestEffort(session: ServerSSESession) {
    runSuspendCatching {
        session.send(ServerSentEvent(event = SSE_EVENT_RECONNECT, retry = defaultSseRetryMillis()))
    }
}

/**
 * Configures proxy- and cache-safe response headers for direct Ktor SSE responses: adds
 * `X-Accel-Buffering: no` when absent and appends the SSE `Cache-Control` value unless existing
 * values already carry `no-transform`. [sseWithConventions] sets the combined values before
 * sending, so this is a no-op for those routes.
 */
@Suppress("DEPRECATION")
fun Route.configureSseResponseHeaders() {
    intercept(ApplicationCallPipeline.Call) {
        context.response.pipeline.intercept(ApplicationSendPipeline.Before) { subject ->
            if (subject is SSEServerContent) {
                if (!context.response.headers.contains(SSE_HEADER_ACCEL_BUFFERING)) {
                    context.response.headers.append(SSE_HEADER_ACCEL_BUFFERING, SSE_VALUE_ACCEL_BUFFERING)
                }
                val hasNoTransform =
                    context.response.headers
                        .allValues()
                        .getAll(HttpHeaders.CacheControl)
                        .orEmpty()
                        .any { it.contains("no-transform") }
                if (!hasNoTransform) {
                    context.response.headers.append(HttpHeaders.CacheControl, SSE_VALUE_CACHE_CONTROL)
                }
            }
        }
        proceed()
    }
}

/**
 * Enforces [limiter] before an SSE route upgrades the HTTP response to `200 OK`, returning
 * `429 TOO_MANY_SSE_CONNECTIONS` when the user or global connection cap is exceeded.
 */
@Suppress("DEPRECATION")
fun Route.enforceSseConnectionLimit(limiter: SseConnectionLimiter) {
    configureSseResponseHeaders()
    intercept(ApplicationCallPipeline.Call) {
        val userId = context.currentUserIdOrNull()
        when {
            context.response.isCommitted || context.isHandled -> {
                finish()
            }

            userId == null || !limiter.tryAcquire(userId) -> {
                context.respondProblem(
                    status = HttpStatusCode.TooManyRequests,
                    code = "TOO_MANY_SSE_CONNECTIONS",
                    detail = "Too many active live streams",
                )
                finish()
            }

            else -> {
                try {
                    proceed()
                } finally {
                    limiter.release(userId)
                }
            }
        }
    }
}

/**
 * Shared tuning/conventions for every long-lived SSE route (`GET .../live` endpoints) in this
 * app, so unrelated features don't each reinvent slightly different heartbeat/reconnect timing
 * or event names for the same generic SSE lifecycle concerns.
 */
val SSE_HEARTBEAT_PERIOD = 30.seconds
val RECONNECT_WARNING_LEAD_TIME = 60.seconds
val RECONNECT_WARNING_MAX_JITTER = 15.seconds
const val SSE_RETRY_MIN_MILLIS = 3_000L
const val SSE_RETRY_MAX_MILLIS = 6_000L
const val SSE_HEADER_ACCEL_BUFFERING = "X-Accel-Buffering"
const val SSE_VALUE_ACCEL_BUFFERING = "no"
const val SSE_VALUE_CACHE_CONTROL = "$DEFAULT_CACHE_CONTROL, no-cache, no-transform"

/** Sent shortly before the caller's JWT expires, so the client knows to reconnect with a fresh
 * token rather than silently losing the stream. */
const val SSE_EVENT_RECONNECT = "reconnect"

fun defaultSseRetryMillis(): Long = Random.nextLong(SSE_RETRY_MIN_MILLIS, SSE_RETRY_MAX_MILLIS + 1)

fun defaultReconnectWarningJitter(): Duration =
    Random.nextLong(from = 0L, until = RECONNECT_WARNING_MAX_JITTER.inWholeMilliseconds + 1).milliseconds

/**
 * Runs [collect] (an SSE route's main event-collection loop) alongside the conventional
 * reconnect-warning timer, and always cancels that timer once [collect] returns — by any route,
 * whether it ran to its own timeout or ended early because
 * [com.mozgobolt.core.utility.functions.collectWhileAccessSessionActive] detected a revoked
 * session. Every `GET .../live` route schedules this timer with a bare `launch { }` alongside its
 * collection loop; without an explicit cancel, that timer is an un-awaited sibling coroutine that
 * keeps the whole handler's coroutine scope — and so the underlying connection — alive until it
 * fires on its own, up to [remainingTokenValidity] minus [RECONNECT_WARNING_LEAD_TIME] later, even
 * though the collection loop the client actually cares about already ended.
 */
suspend fun runSseCollectionWithReconnectWarning(
    remainingTokenValidity: Duration,
    sendReconnectEvent: suspend () -> Unit,
    jitterProvider: () -> Duration = ::defaultReconnectWarningJitter,
    collect: suspend CoroutineScope.() -> Unit,
) {
    val jitter = jitterProvider().coerceIn(Duration.ZERO, RECONNECT_WARNING_MAX_JITTER)
    val delayDuration =
        (remainingTokenValidity - RECONNECT_WARNING_LEAD_TIME - jitter).coerceAtLeast(Duration.ZERO)
    coroutineScope {
        val reconnectWarning =
            launch {
                delay(delayDuration)
                sendReconnectEvent()
            }
        try {
            collect()
        } finally {
            reconnectWarning.cancel()
        }
    }
}
