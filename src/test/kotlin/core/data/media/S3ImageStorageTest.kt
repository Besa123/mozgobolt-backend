/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media

import com.mozgobolt.core.domain.media.ImageStorageUnavailableException
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.resilience.ExternalServiceResiliencePolicies
import com.mozgobolt.core.resilience.ResiliencePolicy
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import kotlinx.coroutines.runBlocking
import software.amazon.awssdk.core.ResponseInputStream
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.PutObjectResponse
import software.amazon.awssdk.services.s3.model.S3Error
import java.io.ByteArrayInputStream
import java.net.ServerSocket
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class S3ImageStorageTest {
    private fun freshResilience(): ResiliencePolicy {
        val profile = ExternalServiceResiliencePolicies.create().s3
        return ResiliencePolicy(CircuitBreaker.of("test-s3-breaker", profile.circuitBreaker.circuitBreakerConfig))
    }

    private class FakeS3Client : S3Client {
        val stored = mutableMapOf<String, ByteArray>()
        var lastPutBucket: String? = null
        var lastDeleteObjectKeys: List<String>? = null
        val deleteBatches = mutableListOf<List<String>>()
        var deleteErrors: List<S3Error> = emptyList()
        var closed = false

        override fun serviceName(): String = "s3"

        override fun close() {
            closed = true
        }

        override fun putObject(
            putObjectRequest: PutObjectRequest,
            requestBody: RequestBody,
        ): PutObjectResponse {
            lastPutBucket = putObjectRequest.bucket()
            stored[putObjectRequest.key()] = requestBody.contentStreamProvider().newStream().readAllBytes()
            return PutObjectResponse.builder().build()
        }

        override fun getObject(getObjectRequest: GetObjectRequest): ResponseInputStream<GetObjectResponse> {
            val bytes = stored[getObjectRequest.key()] ?: throw NoSuchKeyException.builder().build()
            return ResponseInputStream(GetObjectResponse.builder().build(), ByteArrayInputStream(bytes))
        }

        override fun deleteObjects(deleteObjectsRequest: DeleteObjectsRequest): DeleteObjectsResponse {
            val keys = deleteObjectsRequest.delete().objects().map { it.key() }
            lastDeleteObjectKeys = keys
            deleteBatches += keys
            val failedKeys = deleteErrors.map { it.key() }.toSet()
            keys.filterNot { it in failedKeys }.forEach(stored::remove)
            return DeleteObjectsResponse.builder().errors(deleteErrors).build()
        }
    }

    @Test
    fun `close releases the owned S3 client`() {
        val client = FakeS3Client()

        S3ImageStorage(client, "test-bucket", freshResilience()).close()

        assertTrue(client.closed)
    }

    @Test
    fun `store then read round-trips the exact bytes`() {
        runBlocking {
            val client = FakeS3Client()
            val storage = S3ImageStorage(client, "test-bucket", freshResilience())

            storage.store("key-1", byteArrayOf(1, 2, 3))

            assertEquals(listOf<Byte>(1, 2, 3), storage.read("key-1")?.toList())
            assertEquals("test-bucket", client.lastPutBucket)
        }
    }

    @Test
    fun `reading a key that was never stored returns null, not an exception`() {
        runBlocking {
            val storage = S3ImageStorage(FakeS3Client(), "test-bucket", freshResilience())

            assertNull(storage.read("never-stored"))
        }
    }

    @Test
    fun `deleteBestEffort removes every requested key`() {
        runBlocking {
            val client = FakeS3Client()
            val storage = S3ImageStorage(client, "test-bucket", freshResilience())
            storage.store("key-1", byteArrayOf(1))
            storage.store("key-2", byteArrayOf(2))

            storage.deleteBestEffort(listOf("key-1", "key-2"))

            assertNull(storage.read("key-1"))
            assertNull(storage.read("key-2"))
            assertEquals(listOf("key-1", "key-2"), client.lastDeleteObjectKeys)
        }
    }

    @Test
    fun `deleteBestEffort with an empty list never calls S3 at all`() {
        runBlocking {
            val client = FakeS3Client()
            val storage = S3ImageStorage(client, "test-bucket", freshResilience())

            storage.deleteBestEffort(emptyList())

            assertEquals(null, client.lastDeleteObjectKeys)
        }
    }

    @Test
    fun `deleteBestEffort observes partial failures returned by S3`() {
        runBlocking {
            val client =
                FakeS3Client().apply {
                    stored["key-1"] = byteArrayOf(1)
                    deleteErrors =
                        listOf(
                            S3Error
                                .builder()
                                .key("key-1")
                                .code("AccessDenied")
                                .build(),
                        )
                }
            val storage = S3ImageStorage(client, "test-bucket", freshResilience())

            storage.deleteBestEffort(listOf("key-1"))

            assertEquals(listOf<Byte>(1), client.stored["key-1"]?.toList())
        }
    }

    @Test
    fun `a client that throws on delete is swallowed, not propagated`() {
        runBlocking {
            val client =
                object : S3Client by FakeS3Client() {
                    override fun deleteObjects(deleteObjectsRequest: DeleteObjectsRequest): DeleteObjectsResponse =
                        throw SimulatedS3Failure()
                }
            val storage = S3ImageStorage(client, "test-bucket", freshResilience())

            // Must not throw — deleteBestEffort's whole contract is "log and move on."
            storage.deleteBestEffort(listOf("key-1"))
            assertTrue(true)
        }
    }

    private class SimulatedS3Failure : RuntimeException("S3 is down")

    @Test
    fun `a wedged endpoint fails within the configured api call timeout, not indefinitely`() {
        val serverSocket = ServerSocket(0)
        val acceptThread =
            Thread {
                // Accept and hold the connection open forever — never write a response, never close.
                runCatching { serverSocket.accept() }.fold(onSuccess = {}, onFailure = {})
            }.apply {
                isDaemon = true
                start()
            }

        try {
            val client =
                S3ImageStorage.buildClient(
                    AppConfig.ObjectStorage(
                        enabled = true,
                        endpoint = "http://127.0.0.1:${serverSocket.localPort}",
                        bucket = "test-bucket",
                        accessKeyId = "test-access-key",
                        secretAccessKey = "test-secret-key",
                        region = "auto",
                        apiCallTimeoutMs = 500,
                        apiCallAttemptTimeoutMs = 500,
                    ),
                )
            val storage = S3ImageStorage(client, "test-bucket", freshResilience())

            var threw = false
            val elapsedMs =
                measureTimeMillis {
                    runBlocking {
                        runCatching { storage.store("key-1", byteArrayOf(1)) }.onFailure { threw = true }
                    }
                }

            assertTrue(threw, "expected the call to fail against a wedged endpoint, not silently succeed")
            // Generous upper bound — this asserts "doesn't hang indefinitely" (an unbounded client
            // would hang until the OS-level TCP timeout, which can be minutes), not an exact number.
            assertTrue(
                elapsedMs < 5_000,
                "expected the call to give up near the configured timeout, took ${elapsedMs}ms",
            )
        } finally {
            serverSocket.close()
            acceptThread.join(1_000)
        }
    }

    @Test
    fun `store, read, deleteKeys, and deleteBestEffort enforce key validation parity`() {
        runBlocking {
            val storage = S3ImageStorage(FakeS3Client(), "test-bucket", freshResilience())

            listOf("../escape", "not safe!", "").forEach { badKey ->
                assertFailsWith<IllegalArgumentException> { storage.store(badKey, byteArrayOf(1)) }
                assertFailsWith<IllegalArgumentException> { storage.read(badKey) }
                assertFailsWith<IllegalArgumentException> { storage.deleteKeys(listOf(badKey)) }
                assertFailsWith<IllegalArgumentException> { storage.deleteBestEffort(listOf(badKey)) }
            }
        }
    }

    @Test
    fun `deleteKeys chunks requests at 1000 keys and returns failed keys`() {
        runBlocking {
            val client =
                FakeS3Client().apply {
                    deleteErrors = listOf(S3Error.builder().key("vehicles/1/k-5").code("InternalError").build())
                }
            val storage = S3ImageStorage(client, "test-bucket", freshResilience())
            val keys = (1..1_005).map { idx -> "vehicles/1/k-$idx" }

            val failed = storage.deleteKeys(keys)

            assertEquals(listOf(1_000, 5), client.deleteBatches.map { it.size })
            assertEquals(setOf("vehicles/1/k-5"), failed)
        }
    }

    @Test
    fun `deleteKeys fails closed on entire batch when S3Error key is null`() {
        runBlocking {
            val client =
                FakeS3Client().apply {
                    deleteErrors = listOf(S3Error.builder().code("InternalError").build())
                }
            val storage = S3ImageStorage(client, "test-bucket", freshResilience())
            val keys = listOf("vehicles/1/a", "vehicles/1/b")

            val failed = storage.deleteKeys(keys)

            assertEquals(keys.toSet(), failed)
        }
    }

    @Test
    fun `transport failures map to ImageStorageUnavailableException on store, read, and deleteKeys`() {
        runBlocking {
            val failingClient =
                object : S3Client by FakeS3Client() {
                    override fun putObject(
                        putObjectRequest: PutObjectRequest,
                        requestBody: RequestBody,
                    ): PutObjectResponse = throw SdkClientException.create("s3 down")

                    override fun getObject(getObjectRequest: GetObjectRequest): ResponseInputStream<GetObjectResponse> =
                        throw SdkClientException.create("s3 down")

                    override fun deleteObjects(deleteObjectsRequest: DeleteObjectsRequest): DeleteObjectsResponse =
                        throw SdkClientException.create("s3 down")
                }
            val storage = S3ImageStorage(failingClient, "test-bucket", freshResilience())

            assertFailsWith<ImageStorageUnavailableException> { storage.store("vehicles/1/a", byteArrayOf(1)) }
            assertFailsWith<ImageStorageUnavailableException> { storage.read("vehicles/1/a") }
            assertFailsWith<ImageStorageUnavailableException> { storage.deleteKeys(listOf("vehicles/1/a")) }
        }
    }
}
