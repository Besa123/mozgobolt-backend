/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.auth0.jwt.JWT
import com.mozgobolt.core.di.APP_LIFECYCLE_ATTRIBUTE
import com.mozgobolt.core.di.ApplicationLifecycleState
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.routing.dto.response.ProblemJson
import com.mozgobolt.core.testAccessTokenFor
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.bearer
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.testApplication
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Regression guard for a bug a security probe suite found against the real app: every `GET .../live`
 * route scheduled its reconnect-warning timer with a bare `launch { }` alongside its collection loop.
 * When the collection loop ended early (the access token's session family was revoked mid-stream),
 * that timer — still scheduled for up to [RECONNECT_WARNING_LEAD_TIME] before the token's own
 * ~15-minute expiry — was never cancelled, so the handler's coroutine scope, and the SSE connection
 * with it, stayed open regardless: a revoked buyer kept receiving live vehicle locations for up to
 * fifteen more minutes. [runSseCollectionWithReconnectWarning] must always cancel that timer once
 * the collection loop returns, by any path.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SseConventionsTest {
    @Test
    fun `the reconnect timer is cancelled, and never fires, when the collection loop ends well before it`() =
        runTest {
            var reconnectEventsSent = 0

            runSseCollectionWithReconnectWarning(
                remainingTokenValidity = 15.minutes,
                sendReconnectEvent = { reconnectEventsSent++ },
            ) {
                // The collection loop itself ends almost immediately, long before the reconnect
                // timer (due at 15min - 60s) would ever fire.
            }

            // runTest's virtual clock would have let a still-running (uncancelled) delay complete;
            // reaching this line at all, with no reconnect event, is the regression guard.
            assertEquals(0, reconnectEventsSent)
        }

    @Test
    fun `the reconnect event still fires when the collection loop genuinely outlives the lead time`() =
        runTest {
            var reconnectEventsSent = 0

            runSseCollectionWithReconnectWarning(
                remainingTokenValidity = 90.seconds,
                sendReconnectEvent = { reconnectEventsSent++ },
            ) {
                delay(90.seconds)
            }

            assertEquals(1, reconnectEventsSent)
        }

    @Test
    fun `SseConnectionLimiter enforces maxPerUser and maxTotal and releases cleanly`() {
        val limiter = SseConnectionLimiter(maxPerUser = 2, maxTotal = 3)

        assertTrue(limiter.tryAcquire(userId = 1))
        assertTrue(limiter.tryAcquire(userId = 1))
        assertFalse(limiter.tryAcquire(userId = 1))
        assertTrue(limiter.tryAcquire(userId = 2))
        assertFalse(limiter.tryAcquire(userId = 3))

        limiter.release(userId = 1)
        assertTrue(limiter.tryAcquire(userId = 3))
        limiter.release(userId = 999)
        limiter.release(userId = 1)
        limiter.release(userId = 2)
        limiter.release(userId = 3)
        assertTrue(limiter.tryAcquire(userId = 1))
    }

    @Test
    fun `SseConnectionLimiter survives high-concurrency contention without leaking or exceeding maxPerUser`() =
        runBlocking {
            val limiter = SseConnectionLimiter(maxPerUser = 3, maxTotal = 50)
            val successes =
                coroutineScope {
                    (1..200)
                        .map {
                            async(Dispatchers.Default) {
                                if (limiter.tryAcquire(userId = 42)) {
                                    delay(5)
                                    limiter.release(userId = 42)
                                    true
                                } else {
                                    false
                                }
                            }
                        }.awaitAll()
                }
            assertTrue(successes.any { it })
            assertTrue(limiter.tryAcquire(userId = 42))
            assertTrue(limiter.tryAcquire(userId = 42))
            assertTrue(limiter.tryAcquire(userId = 42))
            assertFalse(limiter.tryAcquire(userId = 42))
        }

    @Test
    fun `runSseCollectionWithReconnectWarning applies injected jitter before firing`() =
        runTest {
            var reconnectEventsSent = 0

            runSseCollectionWithReconnectWarning(
                remainingTokenValidity = 90.seconds,
                sendReconnectEvent = { reconnectEventsSent++ },
                jitterProvider = { 10.seconds },
            ) {
                // Lead time (60s) + jitter (10s) => fires at 90s - 70s = 20s.
                delay(19.seconds)
                assertEquals(0, reconnectEventsSent)
                delay(2.seconds)
                assertEquals(1, reconnectEventsSent)
            }
        }

    @Test
    fun `runSseCollectionWithReconnectWarning clamps delay to zero when remaining validity is small`() =
        runTest {
            var reconnectEventsSent = 0

            runSseCollectionWithReconnectWarning(
                remainingTokenValidity = 30.seconds,
                sendReconnectEvent = { reconnectEventsSent++ },
                jitterProvider = { 15.seconds },
            ) {
                delay(1.seconds)
                assertEquals(1, reconnectEventsSent)
            }
        }

    @Test
    fun `configureSseResponseHeaders sets X-Accel-Buffering and Cache-Control only on SSE responses`() =
        testApplication {
            application {
                configureDefaultHeaders()
                install(SSE)
                this.routing {
                    configureSseResponseHeaders()
                    route("/live") {
                        sseWithConventions {
                            send(ServerSentEvent(data = "ok"))
                        }
                    }
                    get("/limited") {
                        call.respondText("too many", status = HttpStatusCode.TooManyRequests)
                    }
                }
            }

            val sseResponse = client.get("/live")
            assertEquals(HttpStatusCode.OK, sseResponse.status)
            assertEquals(
                listOf(SSE_VALUE_ACCEL_BUFFERING),
                sseResponse.headers.getAll(SSE_HEADER_ACCEL_BUFFERING),
            )
            assertEquals(
                listOf(SSE_VALUE_CACHE_CONTROL),
                sseResponse.headers.getAll(HttpHeaders.CacheControl),
            )

            val limitedResponse = client.get("/limited")
            assertEquals(HttpStatusCode.TooManyRequests, limitedResponse.status)
            assertNull(limitedResponse.headers[SSE_HEADER_ACCEL_BUFFERING])
            assertEquals(
                listOf(DEFAULT_CACHE_CONTROL),
                limitedResponse.headers.getAll(HttpHeaders.CacheControl),
            )
        }

    @Test
    fun `sseWithConventions registers its route as GET and rejects POST with 405`() =
        testApplication {
            application {
                install(SSE)
                configureStatusPages()
                this.routing {
                    route("/live") {
                        sseWithConventions {
                            send(ServerSentEvent(data = "ok"))
                        }
                    }
                }
            }

            val getResponse = client.get("/live")
            val postResponse = client.post("/live")

            assertEquals(HttpStatusCode.OK, getResponse.status)
            assertEquals(HttpStatusCode.MethodNotAllowed, postResponse.status)
        }

    @Test
    fun `sseWithConventions emits reconnect and closes immediately when already draining`() =
        testApplication {
            val lifecycle = ApplicationLifecycleState().apply { markDraining() }
            var handlerRan = false
            application {
                install(SSE)
                attributes.put(APP_LIFECYCLE_ATTRIBUTE, lifecycle)
                routing {
                    route("/live") {
                        sseWithConventions {
                            handlerRan = true
                            delay(30.seconds)
                        }
                    }
                }
            }

            val body = client.get("/live").bodyAsText()

            assertFalse(handlerRan)
            assertTrue(body.contains("event: reconnect"))
        }

    @Test
    fun `sseWithConventions emits reconnect and cancels active stream when drain starts`() =
        testApplication {
            val lifecycle = ApplicationLifecycleState().apply { markStarted() }
            application {
                install(SSE)
                attributes.put(APP_LIFECYCLE_ATTRIBUTE, lifecycle)
                routing {
                    route("/live") {
                        sseWithConventions {
                            send(ServerSentEvent(data = "hello"))
                            delay(30.seconds)
                        }
                    }
                }
            }

            val body =
                coroutineScope {
                    val responseDeferred = async { client.get("/live").bodyAsText() }
                    launch {
                        delay(150)
                        lifecycle.markDraining()
                    }
                    responseDeferred.await()
                }

            assertTrue(body.contains("data: hello"))
            assertTrue(body.contains("event: reconnect"))
        }

    @Test
    fun `SseConnectionLimiter enforces maxPerIp across distinct users while allowing distinct IPs`() {
        val limiter = SseConnectionLimiter(maxPerUser = 6, maxPerIp = 3, maxTotal = 50)

        assertTrue(limiter.tryAcquire(userId = 1, sourceIpKey = "ip:203.0.113.10"))
        assertTrue(limiter.tryAcquire(userId = 2, sourceIpKey = "ip:203.0.113.10"))
        assertTrue(limiter.tryAcquire(userId = 3, sourceIpKey = "ip:203.0.113.10"))
        assertFalse(limiter.tryAcquire(userId = 4, sourceIpKey = "ip:203.0.113.10"))
        assertTrue(limiter.tryAcquire(userId = 4, sourceIpKey = "ip:203.0.113.11"))

        limiter.release(userId = 2, sourceIpKey = "ip:203.0.113.10")
        assertTrue(limiter.tryAcquire(userId = 5, sourceIpKey = "ip:203.0.113.10"))
    }

    @Test
    fun `SseConnectionLimiter coordinates cluster-wide per-IP and per-user leases via leaseStore`() =
        runBlocking {
            val sharedStore =
                object : SseConnectionLeaseStore {
                    private val userLeases = ConcurrentHashMap<Long, MutableSet<String>>()
                    private val ipLeases = ConcurrentHashMap<String, MutableSet<String>>()

                    override suspend fun tryAcquire(request: SseLeaseRequest): SseLeaseAcquireResult {
                        synchronized(this) {
                            val users = userLeases.getOrPut(request.userId) { mutableSetOf() }
                            val ips = ipLeases.getOrPut(request.sourceIpKey) { mutableSetOf() }
                            if (users.size >= request.maxPerUser || ips.size >= request.maxPerIp) {
                                return SseLeaseAcquireResult.LimitExceeded
                            }
                            users.add(request.leaseId)
                            ips.add(request.leaseId)
                            return SseLeaseAcquireResult.Acquired
                        }
                    }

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
                    ) {
                        synchronized(this) {
                            userLeases[userId]?.remove(leaseId)
                            ipLeases[sourceIpKey]?.remove(leaseId)
                        }
                    }
                }
            val nodeA = SseConnectionLimiter(maxPerUser = 6, maxPerIp = 2, leaseStore = sharedStore)
            val nodeB = SseConnectionLimiter(maxPerUser = 6, maxPerIp = 2, leaseStore = sharedStore)

            val lease1 = checkNotNull(nodeA.tryAcquireLease(userId = 10, sourceIpKey = "ip:198.51.100.1"))
            val lease2 = checkNotNull(nodeB.tryAcquireLease(userId = 11, sourceIpKey = "ip:198.51.100.1"))
            assertNull(nodeA.tryAcquireLease(userId = 12, sourceIpKey = "ip:198.51.100.1"))
            val distinctIp = checkNotNull(nodeA.tryAcquireLease(userId = 12, sourceIpKey = "ip:198.51.100.2"))

            nodeB.releaseLease(lease2)
            val reacquired = checkNotNull(nodeA.tryAcquireLease(userId = 13, sourceIpKey = "ip:198.51.100.1"))

            nodeA.releaseLease(lease1)
            nodeA.releaseLease(distinctIp)
            nodeA.releaseLease(reacquired)
        }

    @Test
    fun `enforceSseConnectionLimit blocks Sybil multi-user connections from one canonical IP`() =
        testApplication {
            val streamHeld = CompletableDeferred<Unit>()
            val releaseStreams = CompletableDeferred<Unit>()
            val limiter = SseConnectionLimiter(maxPerUser = 6, maxPerIp = 1, maxTotal = 10)
            application {
                install(XForwardedHeaders)
                install(SSE)
                install(Authentication) {
                    bearer("auth-jwt") {
                        authenticate { credential -> JWTPrincipal(JWT.decode(credential.token)) }
                    }
                }
                routing {
                    authenticate("auth-jwt") {
                        route("/live") {
                            enforceSseConnectionLimit(limiter)
                            sseWithConventions {
                                streamHeld.complete(Unit)
                                releaseStreams.await()
                                send(ServerSentEvent(data = "ok"))
                            }
                        }
                    }
                }
            }

            val token101 = testAccessTokenFor(userId = 101)
            val token102 = testAccessTokenFor(userId = 102)

            withTimeout(10.seconds) {
                coroutineScope {
                    val firstStream =
                        async {
                            client.get("/live") {
                                header(HttpHeaders.Authorization, "Bearer $token101")
                                header(HttpHeaders.XForwardedFor, "203.0.113.55")
                            }
                        }
                    try {
                        streamHeld.await()

                        val blockedSameIpDifferentUser =
                            client.get("/live") {
                                header(HttpHeaders.Authorization, "Bearer $token102")
                                header(HttpHeaders.XForwardedFor, "203.0.113.55")
                            }
                        assertEquals(HttpStatusCode.TooManyRequests, blockedSameIpDifferentUser.status)

                        releaseStreams.complete(Unit)
                        assertEquals(HttpStatusCode.OK, firstStream.await().status)
                    } finally {
                        releaseStreams.complete(Unit)
                        if (!firstStream.isCompleted) firstStream.cancelAndJoin()
                    }
                }
            }

            withTimeout(5.seconds) {
                while (limiter.activeConnections > 0) delay(5.milliseconds)
            }

            val allowedAfterRelease =
                client.get("/live") {
                    header(HttpHeaders.Authorization, "Bearer $token102")
                    header(HttpHeaders.XForwardedFor, "203.0.113.55")
                }
            assertEquals(HttpStatusCode.OK, allowedAfterRelease.status)
        }

    @Test
    fun `cancelling tryAcquireLease mid-flight releases both local and cluster slots`() =
        runBlocking {
            val storeEntered = CompletableDeferred<Unit>()
            val releaseCount = AtomicInteger(0)
            val blockingStore =
                object : SseConnectionLeaseStore {
                    override suspend fun tryAcquire(request: SseLeaseRequest): SseLeaseAcquireResult {
                        storeEntered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                        return SseLeaseAcquireResult.Acquired
                    }

                    override suspend fun renew(
                        leaseId: String,
                        userId: Long,
                        sourceIpKey: String,
                        ttl: Duration,
                    ): Boolean = false

                    override suspend fun release(
                        leaseId: String,
                        userId: Long,
                        sourceIpKey: String,
                    ) {
                        releaseCount.incrementAndGet()
                    }
                }
            val limiter = SseConnectionLimiter(maxPerUser = 1, maxPerIp = 1, leaseStore = blockingStore)
            val acquireJob =
                launch {
                    limiter.tryAcquireLease(userId = 77, sourceIpKey = "ip:198.51.100.77")
                }
            storeEntered.await()
            acquireJob.cancelAndJoin()

            assertEquals(1, releaseCount.get(), "cancelled acquire must release any remote lease attempt")
            assertTrue(
                limiter.tryAcquire(userId = 77, sourceIpKey = "ip:198.51.100.77"),
                "local user/IP slots must not leak when remote acquire is cancelled",
            )
        }

    @Test
    fun `renewLease returns false when store reports lost lease`() =
        runBlocking {
            val lostStore =
                object : SseConnectionLeaseStore {
                    override suspend fun tryAcquire(request: SseLeaseRequest): SseLeaseAcquireResult =
                        SseLeaseAcquireResult.Acquired

                    override suspend fun renew(
                        leaseId: String,
                        userId: Long,
                        sourceIpKey: String,
                        ttl: Duration,
                    ): Boolean = false

                    override suspend fun release(
                        leaseId: String,
                        userId: Long,
                        sourceIpKey: String,
                    ) = Unit
                }
            val limiter = SseConnectionLimiter(maxPerUser = 2, maxPerIp = 2, leaseStore = lostStore)
            val handle = checkNotNull(limiter.tryAcquireLease(userId = 88, sourceIpKey = "ip:198.51.100.88"))
            assertFalse(limiter.renewLease(handle))
            limiter.releaseLease(handle)
        }

    @Test
    fun `withLease cancels stream and releases slots after consecutive renewal failures`() =
        runBlocking {
            val renewals = AtomicInteger(0)
            val released = AtomicInteger(0)
            val failingStore =
                object : SseConnectionLeaseStore {
                    override suspend fun tryAcquire(request: SseLeaseRequest): SseLeaseAcquireResult =
                        SseLeaseAcquireResult.Acquired

                    override suspend fun renew(
                        leaseId: String,
                        userId: Long,
                        sourceIpKey: String,
                        ttl: Duration,
                    ): Boolean {
                        renewals.incrementAndGet()
                        return false
                    }

                    override suspend fun release(
                        leaseId: String,
                        userId: Long,
                        sourceIpKey: String,
                    ) {
                        released.incrementAndGet()
                    }
                }
            val limiter =
                SseConnectionLimiter(
                    maxPerUser = 1,
                    maxPerIp = 1,
                    leaseStore = failingStore,
                    leaseRenewalInterval = 5.milliseconds,
                )
            val handle = checkNotNull(limiter.tryAcquireLease(userId = 89, sourceIpKey = "ip:198.51.100.89"))

            withTimeout(5.seconds) {
                limiter.withLease(handle) {
                    CompletableDeferred<Unit>().await()
                }
            }

            assertEquals(MAX_CONSECUTIVE_SSE_LEASE_RENEWAL_FAILURES, renewals.get())
            assertEquals(1, released.get())
            assertEquals(0, limiter.activeConnections)
        }

    @Test
    fun `defaultSseRetryMillis stays within configured bounds`() {
        repeat(50) {
            val retry = defaultSseRetryMillis()
            assertTrue(retry in SSE_RETRY_MIN_MILLIS..SSE_RETRY_MAX_MILLIS)
        }
    }

    @Test
    fun `enforceSseConnectionLimit maps StoreUnavailable to 503 with Retry-After 5 and releases local slot`() =
        testApplication {
            val unavailableStore =
                object : SseConnectionLeaseStore {
                    override suspend fun tryAcquire(request: SseLeaseRequest): SseLeaseAcquireResult =
                        SseLeaseAcquireResult.StoreUnavailable

                    override suspend fun renew(
                        leaseId: String,
                        userId: Long,
                        sourceIpKey: String,
                        ttl: Duration,
                    ): Boolean = false

                    override suspend fun release(
                        leaseId: String,
                        userId: Long,
                        sourceIpKey: String,
                    ) = Unit
                }
            val limiter = SseConnectionLimiter(maxPerUser = 1, maxPerIp = 1, leaseStore = unavailableStore)
            var handlerCalled = false
            application {
                install(XForwardedHeaders)
                install(SSE)
                install(Authentication) {
                    bearer("auth-jwt") {
                        authenticate { credential -> JWTPrincipal(JWT.decode(credential.token)) }
                    }
                }
                routing {
                    authenticate("auth-jwt") {
                        route("/live") {
                            enforceSseConnectionLimit(limiter)
                            sseWithConventions {
                                handlerCalled = true
                                send(ServerSentEvent(data = "ok"))
                            }
                        }
                    }
                }
            }

            val token = testAccessTokenFor(userId = 201)
            val response =
                client.get("/live") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    header(HttpHeaders.XForwardedFor, "203.0.113.201")
                }

            assertFalse(handlerCalled, "StoreUnavailable must fail closed without falling back to local-only leases")
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertEquals("5", response.headers[HttpHeaders.RetryAfter])
            val problem = ProblemJson.decodeFromString<ProblemDetails>(response.bodyAsText())
            assertEquals(503, problem.status)
            assertEquals("SSE_LEASE_STORE_UNAVAILABLE", problem.code)
            assertEquals(0, limiter.activeConnections)
            assertTrue(
                limiter.tryAcquire(userId = 201, sourceIpKey = "ip:203.0.113.201"),
                "local user/IP slot acquired prior to cluster check must be released on StoreUnavailable",
            )
            limiter.release(userId = 201, sourceIpKey = "ip:203.0.113.201")
        }

    @Test
    fun `enforceSseConnectionLimit maps cluster LimitExceeded to 429 and releases local slot`() =
        testApplication {
            val exhaustedStore =
                object : SseConnectionLeaseStore {
                    override suspend fun tryAcquire(request: SseLeaseRequest): SseLeaseAcquireResult =
                        SseLeaseAcquireResult.LimitExceeded

                    override suspend fun renew(
                        leaseId: String,
                        userId: Long,
                        sourceIpKey: String,
                        ttl: Duration,
                    ): Boolean = false

                    override suspend fun release(
                        leaseId: String,
                        userId: Long,
                        sourceIpKey: String,
                    ) = Unit
                }
            val limiter = SseConnectionLimiter(maxPerUser = 1, maxPerIp = 1, leaseStore = exhaustedStore)
            application {
                install(XForwardedHeaders)
                install(SSE)
                install(Authentication) {
                    bearer("auth-jwt") {
                        authenticate { credential -> JWTPrincipal(JWT.decode(credential.token)) }
                    }
                }
                routing {
                    authenticate("auth-jwt") {
                        route("/live") {
                            enforceSseConnectionLimit(limiter)
                            sseWithConventions {
                                send(ServerSentEvent(data = "ok"))
                            }
                        }
                    }
                }
            }

            val token = testAccessTokenFor(userId = 202)
            val response =
                client.get("/live") {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    header(HttpHeaders.XForwardedFor, "203.0.113.202")
                }

            assertEquals(HttpStatusCode.TooManyRequests, response.status)
            assertNull(response.headers[HttpHeaders.RetryAfter])
            val problem = ProblemJson.decodeFromString<ProblemDetails>(response.bodyAsText())
            assertEquals(429, problem.status)
            assertEquals("TOO_MANY_SSE_CONNECTIONS", problem.code)
            assertEquals(0, limiter.activeConnections)
            assertTrue(limiter.tryAcquire(userId = 202, sourceIpKey = "ip:203.0.113.202"))
            limiter.release(userId = 202, sourceIpKey = "ip:203.0.113.202")
        }

    @Test
    fun `acquireLease propagates CancellationException from lease store and releases local slot`() =
        runBlocking {
            val releaseCount = AtomicInteger(0)
            val cancellingStore =
                object : SseConnectionLeaseStore {
                    override suspend fun tryAcquire(request: SseLeaseRequest): SseLeaseAcquireResult =
                        throw CancellationException("caller cancelled")

                    override suspend fun renew(
                        leaseId: String,
                        userId: Long,
                        sourceIpKey: String,
                        ttl: Duration,
                    ): Boolean = false

                    override suspend fun release(
                        leaseId: String,
                        userId: Long,
                        sourceIpKey: String,
                    ) {
                        releaseCount.incrementAndGet()
                    }
                }
            val limiter = SseConnectionLimiter(maxPerUser = 1, maxPerIp = 1, leaseStore = cancellingStore)

            val thrown =
                assertFailsWith<CancellationException> {
                    limiter.acquireLease(userId = 203, sourceIpKey = "ip:203.0.113.203")
                }
            assertIs<CancellationException>(thrown)
            assertEquals(1, releaseCount.get())
            assertEquals(0, limiter.activeConnections)
            assertTrue(limiter.tryAcquire(userId = 203, sourceIpKey = "ip:203.0.113.203"))
            limiter.release(userId = 203, sourceIpKey = "ip:203.0.113.203")
        }
}
