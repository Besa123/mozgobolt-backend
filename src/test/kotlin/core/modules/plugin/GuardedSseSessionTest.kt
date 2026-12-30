/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.testApplication
import io.ktor.sse.ServerSentEvent
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.io.Sink
import kotlinx.io.readString
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import io.ktor.utils.io.readBuffer as readRemainingBuffer

class GuardedSseSessionTest {
    @Test
    fun `only admitted frames appear on the guarded SSE response`() =
        testApplication {
            application {
                install(SSE)
                routing {
                    route("/guarded-live") {
                        guardedSseWithConventions {
                            assertFalse(sendGuarded(ServerSentEvent(data = "discarded")) { false })
                            send(ServerSentEvent(data = "visible"))
                        }
                    }
                }
            }

            val response = client.get("/guarded-live")

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(SSE_VALUE_CACHE_CONTROL, response.headers["Cache-Control"])
            val dataLines =
                response
                    .bodyAsText()
                    .lineSequence()
                    .filter { it.startsWith("data:") }
                    .toList()
            assertEquals(listOf("data: visible"), dataLines)
        }

    @Test
    fun `buffer handoff runs under the authorization lock but flushing does not`() =
        testApplication {
            application {
                routing {
                    get("/buffered-frame") {
                        val lock = Any()
                        val buffer = ByteChannel()
                        val output = observedOutput(buffer, lock)
                        val session = GuardedSseSession(output, call, currentCoroutineContext())
                        assertTrue(
                            session.sendGuarded(ServerSentEvent(data = "visible")) { handoff ->
                                synchronized(lock) { handoff() }
                                true
                            },
                        )
                        session.close()
                        call.respondText(buffer.readRemainingBuffer().readString())
                    }
                }
            }

            val response = client.get("/buffered-frame")

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("data: visible\r\n\r\n", response.bodyAsText())
        }

    @Test
    fun `a stalled write cancels the output and the stream`() =
        testApplication {
            application {
                routing {
                    get("/stalled-frame") {
                        val buffer = ByteChannel()
                        val output =
                            object : ByteWriteChannel by buffer {
                                override suspend fun flush(): Nothing = awaitCancellation()
                            }
                        val owner = Job()
                        val session = GuardedSseSession(output, call, owner, writeTimeout = 20.milliseconds)

                        assertFailsWith<CancellationException> { session.send(ServerSentEvent(data = "visible")) }

                        assertTrue(buffer.isClosedForWrite)
                        assertTrue(owner.isCancelled)
                        call.respondText("closed")
                    }
                }
            }

            assertEquals("closed", client.get("/stalled-frame").bodyAsText())
        }

    @Test
    fun `a frame waiting for the writer checks admission when the writer becomes available`() =
        testApplication {
            application {
                routing {
                    get("/queued-frame") {
                        val output = ByteChannel()
                        coroutineScope {
                            val flushStarted = CompletableDeferred<Unit>()
                            val releaseFlush = CompletableDeferred<Unit>()
                            val isAllowed = AtomicBoolean(true)
                            val gatedOutput =
                                object : ByteWriteChannel by output {
                                    override suspend fun flush() {
                                        flushStarted.complete(Unit)
                                        releaseFlush.await()
                                        output.flush()
                                    }
                                }
                            val session = GuardedSseSession(gatedOutput, call, coroutineContext)
                            val first = async { session.send(ServerSentEvent(data = "first")) }
                            flushStarted.await()
                            val queued =
                                async(start = CoroutineStart.UNDISPATCHED) {
                                    session.sendGuarded(ServerSentEvent(data = "not visible")) { handoff ->
                                        isAllowed.get().also { if (it) handoff() }
                                    }
                                }

                            isAllowed.set(false)
                            releaseFlush.complete(Unit)
                            first.await()
                            assertFalse(queued.await())
                            session.close()
                        }
                        call.respondText(output.readRemainingBuffer().readString())
                    }
                }
            }

            assertEquals("data: first\r\n\r\n", client.get("/queued-frame").bodyAsText())
        }

    @OptIn(InternalAPI::class)
    private fun observedOutput(
        buffer: ByteChannel,
        lock: Any,
    ): ByteWriteChannel =
        object : ByteWriteChannel by buffer {
            override val writeBuffer: Sink
                get() {
                    check(Thread.holdsLock(lock))
                    return buffer.writeBuffer
                }

            override suspend fun flush() {
                check(!Thread.holdsLock(lock))
                buffer.flush()
            }
        }
}
