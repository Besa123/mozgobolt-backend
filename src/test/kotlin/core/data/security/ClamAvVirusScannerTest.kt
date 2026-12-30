/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.security

import com.mozgobolt.core.domain.security.VirusScanResult
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.resilience.ExternalServiceResiliencePolicies
import com.mozgobolt.core.resilience.ResiliencePolicy
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.retry.Retry
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClamAvVirusScannerTest {
    private fun freshResilience(): ResiliencePolicy {
        val profile = ExternalServiceResiliencePolicies.create().clamAv
        return ResiliencePolicy(
            circuitBreaker =
                CircuitBreaker.of(
                    "test-clamav-breaker",
                    profile.circuitBreaker.circuitBreakerConfig,
                ),
            retry = Retry.of("test-clamav-retry", profile.retry!!.retryConfig),
        )
    }

    @Test
    fun `a daemon that accepts the connection but never replies degrades to Unavailable near the configured timeout`() {
        val serverSocket = ServerSocket(0)
        val acceptThread =
            Thread {
                runCatching { serverSocket.accept() }.fold(onSuccess = {}, onFailure = {})
            }.apply {
                isDaemon = true
                start()
            }

        try {
            val scanner =
                ClamAvVirusScanner(
                    AppConfig.ClamAv(
                        enabled = true,
                        host = "127.0.0.1",
                        port = serverSocket.localPort,
                        timeoutMs = 300,
                    ),
                    resilience = freshResilience(),
                )

            var result: VirusScanResult? = null
            val elapsedMs =
                measureTimeMillis {
                    result = runBlocking { withTempFile { file -> scanner.scan(file) } }
                }

            assertEquals(VirusScanResult.Unavailable, result)
            assertTrue(
                elapsedMs < 5_000,
                "expected the scan to give up near the configured timeout, took ${elapsedMs}ms",
            )
        } finally {
            serverSocket.close()
            acceptThread.join(1_000)
        }
    }

    @Test
    fun `a refused daemon connection degrades to Unavailable`() {
        val unusedPort = ServerSocket(0).use { it.localPort }
        val scanner =
            ClamAvVirusScanner(
                AppConfig.ClamAv(enabled = true, host = "127.0.0.1", port = unusedPort, timeoutMs = 2_000),
                resilience = freshResilience(),
            )

        assertEquals(
            VirusScanResult.Unavailable,
            runBlocking { withTempFile { file -> scanner.scan(file) } },
        )
    }

    @Test
    fun `caller cancellation is propagated instead of becoming Unavailable`() {
        val serverSocket = ServerSocket(0)
        val accepted = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val acceptedSocket = AtomicReference<Socket?>()
        val serverThread =
            Thread {
                try {
                    serverSocket.accept().use { socket ->
                        acceptedSocket.set(socket)
                        accepted.countDown()
                        releaseServer.await()
                    }
                } catch (_: Exception) {
                    // Closing the test socket releases this fixture thread during cleanup.
                }
            }.apply {
                isDaemon = true
                start()
            }

        try {
            val scanner =
                ClamAvVirusScanner(
                    AppConfig.ClamAv(
                        enabled = true,
                        host = "127.0.0.1",
                        port = serverSocket.localPort,
                        timeoutMs = 10_000,
                    ),
                    resilience = freshResilience(),
                )

            runBlocking {
                withTempFile { file ->
                    val scan = async { scanner.scan(file) }
                    assertTrue(
                        withContext(kotlinx.coroutines.Dispatchers.IO) { accepted.await(2, TimeUnit.SECONDS) },
                    )

                    scan.cancelAndJoin()

                    assertTrue(scan.isCancelled)
                }
            }
        } finally {
            releaseServer.countDown()
            acceptedSocket.get()?.close()
            serverSocket.close()
            serverThread.join(1_000)
        }
    }

    @Test
    fun `clean and infected ClamAV protocol responses map to domain scan results`() {
        assertEquals(VirusScanResult.Clean, scanAgainstMockDaemon("stream: OK"))
        assertEquals(
            VirusScanResult.Infected("Eicar-Test-Signature"),
            scanAgainstMockDaemon("stream: /tmp/upload: Eicar-Test-Signature FOUND"),
        )
    }

    @Test
    fun `a transient connection failure retries and re-reads the file from byte 0 via INSTREAM`() {
        val payload = ByteArray(16_384) { index -> (index % 251).toByte() }
        MockClamAvDaemon("stream: OK", dropFirstScanConnection = true).use { daemon ->
            val scanner =
                ClamAvVirusScanner(
                    AppConfig.ClamAv(
                        enabled = true,
                        host = "127.0.0.1",
                        port = daemon.port,
                        timeoutMs = 3_000,
                    ),
                    resilience = freshResilience(),
                )

            val result = runBlocking { withTempFile(payload) { file -> scanner.scan(file) } }

            assertEquals(VirusScanResult.Clean, result)
            daemon.throwIfFailed()
            assertEquals(2, daemon.receivedStreams.size)
            assertContentEquals(payload, daemon.receivedStreams[0])
            assertContentEquals(payload, daemon.receivedStreams[1])
        }
    }

    private fun scanAgainstMockDaemon(response: String): VirusScanResult =
        MockClamAvDaemon(response).use { daemon ->
            val scanner =
                ClamAvVirusScanner(
                    AppConfig.ClamAv(
                        enabled = true,
                        host = "127.0.0.1",
                        port = daemon.port,
                        timeoutMs = 3_000,
                    ),
                    resilience = freshResilience(),
                )
            val result = runBlocking { withTempFile { file -> scanner.scan(file) } }
            daemon.throwIfFailed()
            result
        }

    private suspend fun <T> withTempFile(
        bytes: ByteArray = byteArrayOf(1, 2, 3),
        block: suspend (Path) -> T,
    ): T {
        val file = Files.createTempFile("clamav-scan-test-", ".tmp")
        return try {
            Files.write(file, bytes)
            block(file)
        } finally {
            Files.deleteIfExists(file)
        }
    }
}

private class MockClamAvDaemon(
    private val scanResponse: String,
    private val dropFirstScanConnection: Boolean = false,
) : AutoCloseable {
    private val serverSocket = ServerSocket(0)
    private val serverFailure = AtomicReference<Throwable?>()
    private val scanAttempts = AtomicInteger(0)
    val receivedStreams = CopyOnWriteArrayList<ByteArray>()
    private val serverThread =
        Thread(::serve).apply {
            isDaemon = true
            start()
        }

    val port: Int
        get() = serverSocket.localPort

    private fun serve() {
        try {
            while (!serverSocket.isClosed) {
                val socket = acceptNextOrNull() ?: return
                socket.use(::handleConnection)
            }
        } catch (failure: Throwable) {
            serverFailure.set(failure)
        }
    }

    private fun acceptNextOrNull(): Socket? =
        try {
            serverSocket.accept()
        } catch (_: SocketException) {
            null
        }

    private fun handleConnection(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        when (val command = readCommand(input)) {
            "nVERSIONCOMMANDS" -> {
                socket.getOutputStream().apply {
                    write("ClamAV 1.0 | COMMANDS: INSTREAM".toByteArray(StandardCharsets.US_ASCII))
                    write('\n'.code)
                    flush()
                }
            }

            "zINSTREAM" -> {
                receivedStreams.add(readStreamChunks(input))
                if (dropFirstScanConnection && scanAttempts.incrementAndGet() == 1) {
                    socket.setSoLinger(true, 0)
                    return
                }
                socket.getOutputStream().apply {
                    write(scanResponse.toByteArray(StandardCharsets.US_ASCII))
                    write(0)
                    flush()
                }
            }

            else -> {
                error("Unexpected ClamAV command: $command")
            }
        }
    }

    private fun readStreamChunks(input: DataInputStream): ByteArray {
        val received = ByteArrayOutputStream()
        while (true) {
            val chunkSize = input.readInt()
            if (chunkSize == 0) return received.toByteArray()
            received.write(input.readNBytes(chunkSize))
        }
    }

    private fun readCommand(input: DataInputStream): String =
        buildString {
            while (true) {
                val value = input.readUnsignedByte()
                if (value == '\n'.code || value == 0) return@buildString
                append(value.toChar())
            }
        }

    fun throwIfFailed() {
        serverSocket.close()
        serverThread.join(1_000)
        serverFailure.get()?.let { throw AssertionError("mock ClamAV daemon failed", it) }
    }

    override fun close() {
        serverSocket.close()
        serverThread.join(1_000)
    }
}
