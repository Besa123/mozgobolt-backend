/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.di.ApplicationLifecycleState
import com.mozgobolt.core.di.lifecycleState
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.core.utility.functions.runSuspendWithCleanup
import com.mozgobolt.core.utility.functions.runWithCleanup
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.response.respond as respondServerContent

const val MAX_CONCURRENT_SSE_PER_USER = 6
const val MAX_CONCURRENT_SSE_PER_IP = 24
const val MAX_CONCURRENT_SSE_TOTAL = 10_000
internal const val DEFAULT_SOURCE_IP_KEY = "unknown"
private const val SSE_LEASE_STORE_RETRY_AFTER_SECONDS = "5"
internal val DEFAULT_SSE_LEASE_TTL = 90.seconds
internal val DEFAULT_SSE_LEASE_RENEWAL_INTERVAL = 30.seconds
private val SSE_LEASE_RELEASE_TIMEOUT = 5.seconds
internal const val MAX_CONSECUTIVE_SSE_LEASE_RENEWAL_FAILURES = 3

/** Outcome of attempting to acquire a cluster-wide SSE connection lease. */
sealed interface SseLeaseAcquireResult {
    /** Lease was granted and is active until renewed or released. */
    data object Acquired : SseLeaseAcquireResult

    /** Per-user or per-IP lease quota is currently exhausted. */
    data object LimitExceeded : SseLeaseAcquireResult

    /** Lease store was unreachable, timed out, or failed before confirming quota. */
    data object StoreUnavailable : SseLeaseAcquireResult
}

/** Outcome of attempting to acquire a local + optional cluster-wide SSE connection lease. */
sealed interface SseConnectionLeaseAttempt {
    /** Local and optional cluster-wide connection lease acquired. */
    data class Acquired(
        val handle: SseConnectionLeaseHandle,
    ) : SseConnectionLeaseAttempt

    /** Local or cluster-wide SSE connection quota is currently exhausted. */
    data object LimitExceeded : SseConnectionLeaseAttempt

    /** Cluster-wide lease store is unavailable; no local-only fallback was granted. */
    data object StoreUnavailable : SseConnectionLeaseAttempt
}

/** Request parameters for acquiring a cluster-wide SSE connection lease. */
data class SseLeaseRequest(
    val leaseId: String,
    val userId: Long,
    val sourceIpKey: String,
    val maxPerUser: Int,
    val maxPerIp: Int,
    val ttl: Duration,
)

/** Cluster-wide atomic lease store for concurrent SSE streams across application replicas. */
interface SseConnectionLeaseStore {
    /** Whether active leases from this store require periodic background TTL renewal. */
    val isRenewalRequired: Boolean
        get() = true

    /** Attempts to acquire a bounded TTL lease for [request]. */
    suspend fun tryAcquire(request: SseLeaseRequest): SseLeaseAcquireResult

    /** Refreshes the TTL on an active [leaseId]; returns `false` if the lease no longer exists. */
    suspend fun renew(
        leaseId: String,
        userId: Long,
        sourceIpKey: String,
        ttl: Duration,
    ): Boolean

    /** Releases an acquired [leaseId] when the SSE stream closes. */
    suspend fun release(
        leaseId: String,
        userId: Long,
        sourceIpKey: String,
    )
}

/** Local-only [SseConnectionLeaseStore] used when no shared cluster lease backend is configured. */
object NoOpSseConnectionLeaseStore : SseConnectionLeaseStore {
    override val isRenewalRequired: Boolean = false

    override suspend fun tryAcquire(request: SseLeaseRequest): SseLeaseAcquireResult = SseLeaseAcquireResult.Acquired

    override suspend fun renew(
        leaseId: String,
        userId: Long,
        sourceIpKey: String,
        ttl: Duration,
    ): Boolean = true

    override suspend fun release(
        leaseId: String,
        userId: Long,
        sourceIpKey: String,
    ) = Unit
}

/** Opaque handle representing one acquired local + optional cluster-wide SSE connection slot. */
data class SseConnectionLeaseHandle(
    val leaseId: String,
    val userId: Long,
    val sourceIpKey: String,
)

/**
 * Tracks active SSE streams per user, per canonical source IP, and per node so neither a single
 * account nor a multi-account single-IP Sybil swarm can exhaust heap/locks or worker capacity.
 */
class SseConnectionLimiter(
    private val maxPerUser: Int = MAX_CONCURRENT_SSE_PER_USER,
    private val maxPerIp: Int = MAX_CONCURRENT_SSE_PER_IP,
    private val maxTotal: Int = MAX_CONCURRENT_SSE_TOTAL,
    private val leaseStore: SseConnectionLeaseStore = NoOpSseConnectionLeaseStore,
    private val leaseTtl: Duration = DEFAULT_SSE_LEASE_TTL,
    internal val leaseRenewalInterval: Duration = DEFAULT_SSE_LEASE_RENEWAL_INTERVAL,
) {
    init {
        require(maxPerUser >= 0) { "maxPerUser must be non-negative" }
        require(maxPerIp >= 0) { "maxPerIp must be non-negative" }
        require(maxTotal >= 0) { "maxTotal must be non-negative" }
        require(leaseTtl > Duration.ZERO) { "leaseTtl must be positive" }
        require(leaseRenewalInterval > Duration.ZERO) { "leaseRenewalInterval must be positive" }
    }

    private val totalActive = AtomicInteger(0)
    private val perUserActive = ConcurrentHashMap<Long, Int>()
    private val perIpActive = ConcurrentHashMap<String, Int>()

    internal val hasLeaseStore: Boolean
        get() = leaseStore.isRenewalRequired

    internal val activeConnections: Int
        get() = totalActive.get()

    fun tryAcquire(
        userId: Long,
        sourceIpKey: String = DEFAULT_SOURCE_IP_KEY,
    ): Boolean {
        if (!tryIncrementTotal()) return false
        if (!tryIncrementBucket(perUserActive, userId, maxPerUser)) {
            decrementTotalSafely()
            return false
        }
        if (!tryIncrementBucket(perIpActive, sourceIpKey, maxPerIp)) {
            decrementBucket(perUserActive, userId)
            decrementTotalSafely()
            return false
        }
        return true
    }

    fun release(
        userId: Long,
        sourceIpKey: String = DEFAULT_SOURCE_IP_KEY,
    ) {
        val wasUserReleased = decrementBucket(perUserActive, userId)
        val wasIpReleased = decrementBucket(perIpActive, sourceIpKey)
        if (wasUserReleased && wasIpReleased) {
            decrementTotalSafely()
        }
    }

    suspend fun acquireLease(
        userId: Long,
        sourceIpKey: String = DEFAULT_SOURCE_IP_KEY,
    ): SseConnectionLeaseAttempt {
        if (!tryAcquire(userId, sourceIpKey)) return SseConnectionLeaseAttempt.LimitExceeded
        val leaseId = UUID.randomUUID().toString()
        val request =
            SseLeaseRequest(
                leaseId = leaseId,
                userId = userId,
                sourceIpKey = sourceIpKey,
                maxPerUser = maxPerUser,
                maxPerIp = maxPerIp,
                ttl = leaseTtl,
            )
        return when (tryAcquireClusterLease(request)) {
            SseLeaseAcquireResult.Acquired -> {
                SseConnectionLeaseAttempt.Acquired(
                    SseConnectionLeaseHandle(leaseId = leaseId, userId = userId, sourceIpKey = sourceIpKey),
                )
            }

            SseLeaseAcquireResult.LimitExceeded -> {
                release(userId, sourceIpKey)
                SseConnectionLeaseAttempt.LimitExceeded
            }

            SseLeaseAcquireResult.StoreUnavailable -> {
                release(userId, sourceIpKey)
                SseConnectionLeaseAttempt.StoreUnavailable
            }
        }
    }

    private suspend fun tryAcquireClusterLease(request: SseLeaseRequest): SseLeaseAcquireResult =
        try {
            runSuspendCatching { leaseStore.tryAcquire(request) }
                .getOrElse { SseLeaseAcquireResult.StoreUnavailable }
        } catch (cancellation: CancellationException) {
            release(request.userId, request.sourceIpKey)
            releaseClusterLeaseBestEffort(request)
            throw cancellation
        }

    private suspend fun releaseClusterLeaseBestEffort(request: SseLeaseRequest) {
        withContext(NonCancellable) {
            runSuspendCatching {
                leaseStore.release(
                    leaseId = request.leaseId,
                    userId = request.userId,
                    sourceIpKey = request.sourceIpKey,
                )
            }
        }
    }

    /** Refreshes the cluster lease TTL if configured; returns `false` if the lease was lost. */
    suspend fun renewLease(handle: SseConnectionLeaseHandle): Boolean =
        runSuspendCatching {
            leaseStore.renew(
                leaseId = handle.leaseId,
                userId = handle.userId,
                sourceIpKey = handle.sourceIpKey,
                ttl = leaseTtl,
            )
        }.getOrElse { false }

    suspend fun releaseLease(handle: SseConnectionLeaseHandle) {
        runWithCleanup(cleanup = { release(handle.userId, handle.sourceIpKey) }) {
            runSuspendCatching {
                leaseStore.release(
                    leaseId = handle.leaseId,
                    userId = handle.userId,
                    sourceIpKey = handle.sourceIpKey,
                )
            }
        }
    }

    internal suspend fun withLease(
        lease: SseConnectionLeaseHandle,
        proceedBlock: suspend () -> Unit,
    ) {
        try {
            coroutineScope {
                val scope = this
                val renewalJob =
                    if (hasLeaseStore) {
                        launch {
                            renewLeaseLoop(lease) {
                                scope.cancel(SseClusterLeaseLostException())
                            }
                        }
                    } else {
                        null
                    }
                runSuspendWithCleanup(
                    cleanupTimeout = SSE_LEASE_RELEASE_TIMEOUT,
                    cleanup = {
                        renewalJob?.cancel()
                        releaseLease(lease)
                    },
                    block = proceedBlock,
                )
            }
        } catch (_: SseClusterLeaseLostException) {
            // Cluster lease expired or was evicted; ensure parent cancellation still propagates.
            currentCoroutineContext().ensureActive()
        }
    }

    private class SseClusterLeaseLostException : CancellationException("SSE cluster connection lease lost")

    private suspend fun renewLeaseLoop(
        lease: SseConnectionLeaseHandle,
        onLeaseLost: () -> Unit,
    ) {
        var consecutiveFailures = 0
        while (consecutiveFailures < MAX_CONSECUTIVE_SSE_LEASE_RENEWAL_FAILURES) {
            delay(leaseRenewalInterval)
            consecutiveFailures = if (renewLease(lease)) 0 else consecutiveFailures + 1
        }
        onLeaseLost()
    }

    private fun tryIncrementTotal(): Boolean {
        while (true) {
            val currentTotal = totalActive.get()
            if (currentTotal >= maxTotal) return false
            if (totalActive.compareAndSet(currentTotal, currentTotal + 1)) return true
        }
    }

    private fun <K : Any> tryIncrementBucket(
        map: ConcurrentHashMap<K, Int>,
        key: K,
        limit: Int,
    ): Boolean {
        var wasAcquired = false
        map.compute(key) { _, current ->
            val count = current ?: 0
            if (count >= limit) {
                current
            } else {
                wasAcquired = true
                count + 1
            }
        }
        return wasAcquired
    }

    private fun <K : Any> decrementBucket(
        map: ConcurrentHashMap<K, Int>,
        key: K,
    ): Boolean {
        var wasReleased = false
        map.compute(key) { _, current ->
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
        return wasReleased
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
            runSseUntilDrain(this, lifecycle, handler)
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
                    runWithCleanup(cleanup = heartbeat::cancel) {
                        runSseUntilDrain(session, lifecycle) { session.handler() }
                    }
                }
            }
        }
    }
}

private fun Route.sseContentWithConventions(
    createContent: (ApplicationCall, ApplicationLifecycleState) -> OutgoingContent.WriteChannelContent,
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
            call.respondServerContent(createContent(call, call.application.lifecycleState()))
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
                runWithCleanup(cleanup = sessionJob::cancel) {
                    withTimeoutOrNull(DRAIN_RECONNECT_TIMEOUT) {
                        sendDrainReconnectBestEffort(session)
                    }
                }
            }
        runWithCleanup(cleanup = drainWatcher::cancel) {
            sessionJob.join()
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
 * `429 TOO_MANY_SSE_CONNECTIONS` when the user or global connection cap is exceeded, or
 * `503 SSE_LEASE_STORE_UNAVAILABLE` with `Retry-After: 5` when the cluster lease store fails.
 */
@Suppress("DEPRECATION")
fun Route.enforceSseConnectionLimit(limiter: SseConnectionLimiter) {
    configureSseResponseHeaders()
    intercept(ApplicationCallPipeline.Call) {
        if (context.response.isCommitted || context.isHandled) {
            finish()
        } else {
            val lease = acquireLeaseOrRespondProblem(call = context, limiter = limiter)
            if (lease == null) {
                finish()
            } else {
                limiter.withLease(lease) { proceed() }
            }
        }
    }
}

private suspend fun acquireLeaseOrRespondProblem(
    call: ApplicationCall,
    limiter: SseConnectionLimiter,
): SseConnectionLeaseHandle? {
    val userId = call.currentUserIdOrNull()
    val attempt =
        if (userId == null) {
            SseConnectionLeaseAttempt.LimitExceeded
        } else {
            limiter.acquireLease(userId = userId, sourceIpKey = call.sourceIpRateLimitKey())
        }
    return when (attempt) {
        is SseConnectionLeaseAttempt.Acquired -> {
            attempt.handle
        }

        SseConnectionLeaseAttempt.LimitExceeded -> {
            call.respondProblem(
                status = HttpStatusCode.TooManyRequests,
                code = "TOO_MANY_SSE_CONNECTIONS",
                detail = "Too many active live streams",
            )
            null
        }

        SseConnectionLeaseAttempt.StoreUnavailable -> {
            call.response.header(HttpHeaders.RetryAfter, SSE_LEASE_STORE_RETRY_AFTER_SECONDS)
            call.respondProblem(
                status = HttpStatusCode.ServiceUnavailable,
                code = "SSE_LEASE_STORE_UNAVAILABLE",
                detail = "Live stream capacity check is temporarily unavailable",
            )
            null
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
        if (delayDuration == Duration.ZERO) {
            sendReconnectEvent()
            collect()
        } else {
            val reconnectWarning =
                launch {
                    delay(delayDuration)
                    sendReconnectEvent()
                }
            runWithCleanup(cleanup = reconnectWarning::cancel) {
                collect()
            }
        }
    }
}
