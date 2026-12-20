/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.di.APP_LIFECYCLE_ATTRIBUTE
import com.mozgobolt.core.di.ApplicationLifecycleState
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.testApplication
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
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
    fun `defaultSseRetryMillis stays within configured bounds`() {
        repeat(50) {
            val retry = defaultSseRetryMillis()
            assertTrue(retry in SSE_RETRY_MIN_MILLIS..SSE_RETRY_MAX_MILLIS)
        }
    }
}
