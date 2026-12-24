/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import io.ktor.server.application.ApplicationCall
import io.ktor.server.sse.ServerSSESession
import io.ktor.sse.ServerSentEvent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.writeString
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val SSE_FRAME_WRITE_TIMEOUT = 5.seconds

internal class GuardedSseSession(
    private val output: ByteWriteChannel,
    override val call: ApplicationCall,
    override val coroutineContext: CoroutineContext,
    private val writeTimeout: Duration = SSE_FRAME_WRITE_TIMEOUT,
) : ServerSSESession {
    private val writer = Mutex()

    override suspend fun send(event: ServerSentEvent) {
        sendGuarded(event) { handoff ->
            handoff()
            true
        }
    }

    @OptIn(InternalAPI::class)
    suspend fun sendGuarded(
        event: ServerSentEvent,
        authorize: (() -> Unit) -> Boolean,
    ): Boolean {
        val frame = Buffer().apply { writeString("$event\r\n") }
        return withWriteDeadline {
            val writeContext = currentCoroutineContext()
            writer.withLock {
                val wasAccepted =
                    authorize {
                        writeContext.ensureActive()
                        // Transfer the prepared frame to Ktor's output buffer without suspending.
                        // The visibility lock is released before flushing or waiting for the socket.
                        output.writeBuffer.transferFrom(frame)
                    }
                if (wasAccepted) output.flush()
                wasAccepted
            }
        }
    }

    override suspend fun close() {
        withWriteDeadline { writer.withLock { output.flushAndClose() } }
    }

    private suspend fun <T : Any> withWriteDeadline(write: suspend () -> T): T =
        withTimeoutOrNull(writeTimeout) { write() } ?: run {
            val failure = CancellationException("SSE write deadline exceeded")
            output.cancel(failure)
            coroutineContext.cancel(failure)
            throw failure
        }
}
