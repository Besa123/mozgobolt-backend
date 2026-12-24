/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media

import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.media.ImageStorageUnavailableException
import com.mozgobolt.core.domain.media.validateImageStorageKey
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.resilience.ResiliencePolicy
import com.mozgobolt.core.utility.functions.runSuspendCatching
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.resilience4j.bulkhead.BulkheadFullException
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.core.retry.RetryMode
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.Delete
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.ObjectIdentifier
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import java.io.IOException
import java.net.URI
import java.time.Duration
import java.util.concurrent.TimeoutException

private val logger = KotlinLogging.logger {}
private const val DEFAULT_API_CALL_TIMEOUT_MS = 10_000L
private const val S3_MAX_DELETE_BATCH_SIZE = 1_000

class S3ImageStorage(
    private val client: S3Client,
    private val bucket: String,
    resilience: ResiliencePolicy,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    apiCallTimeoutMs: Long = DEFAULT_API_CALL_TIMEOUT_MS,
) : ImageStorage,
    AutoCloseable {
    private val effectiveResilience =
        resilience.withTimeLimiter("s3Operation", Duration.ofMillis(apiCallTimeoutMs))

    override fun close() {
        client.close()
    }

    override suspend fun store(
        key: String,
        bytes: ByteArray,
    ) {
        validateImageStorageKey(key)
        executeS3 {
            client.putObject(
                PutObjectRequest
                    .builder()
                    .bucket(bucket)
                    .key(key)
                    .build(),
                RequestBody.fromBytes(bytes),
            )
        }
    }

    override suspend fun read(key: String): ByteArray? {
        validateImageStorageKey(key)
        return executeS3 {
            try {
                client
                    .getObject(
                        GetObjectRequest
                            .builder()
                            .bucket(bucket)
                            .key(key)
                            .build(),
                    ).use { it.readAllBytes() }
            } catch (e: NoSuchKeyException) {
                logger.debug(e) { "No object for key=$key — treating as absent" }
                null
            }
        }
    }

    override suspend fun deleteKeys(keys: List<String>): Set<String> {
        keys.forEach(::validateImageStorageKey)
        if (keys.isEmpty()) return emptySet()

        val failedKeys = LinkedHashSet<String>()
        keys.chunked(S3_MAX_DELETE_BATCH_SIZE).forEach { batch ->
            deleteBatch(batch, failedKeys)
        }
        return failedKeys
    }

    private suspend fun deleteBatch(
        batch: List<String>,
        failedKeys: MutableSet<String>,
    ) {
        val response =
            executeS3 {
                client.deleteObjects(
                    DeleteObjectsRequest
                        .builder()
                        .bucket(bucket)
                        .delete(
                            Delete
                                .builder()
                                .objects(batch.map { ObjectIdentifier.builder().key(it).build() })
                                .build(),
                        ).build(),
                )
            }
        val errors = response.errors()
        if (errors.any { it.key().isNullOrBlank() }) {
            failedKeys.addAll(batch)
        } else {
            errors.forEach { s3Error ->
                s3Error.key()?.let(failedKeys::add)
            }
        }
        if (errors.isNotEmpty()) {
            logger.warn { "S3 reported ${errors.size} image object deletion failure(s)" }
        }
    }

    override suspend fun deleteBestEffort(keys: List<String>) {
        keys.forEach(::validateImageStorageKey)
        if (keys.isEmpty()) return

        runSuspendCatching {
            deleteKeys(keys)
        }.onError { error ->
            logger.warn(error) { "S3 image-object cleanup failed; requested objects may remain" }
        }
    }

    private suspend fun <T> executeS3(block: () -> T): T =
        runSuspendCatching {
            effectiveResilience.execute {
                runInterruptible(ioDispatcher) { block() }
            }
        }.getOrThrow { error -> mapS3Failure(error) }

    companion object {
        fun buildClient(config: AppConfig.ObjectStorage): S3Client =
            S3Client
                .builder()
                .endpointOverride(URI.create(config.endpoint))
                .region(Region.of(config.region))
                .credentialsProvider(
                    StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(config.accessKeyId, config.secretAccessKey),
                    ),
                ).forcePathStyle(true)
                .overrideConfiguration(
                    ClientOverrideConfiguration
                        .builder()
                        .retryStrategy(RetryMode.STANDARD)
                        .apiCallTimeout(Duration.ofMillis(config.apiCallTimeoutMs))
                        .apiCallAttemptTimeout(Duration.ofMillis(config.apiCallAttemptTimeoutMs))
                        .build(),
                ).build()
    }
}

private fun mapS3Failure(error: Throwable): Throwable =
    when (error) {
        is SdkException,
        is TimeoutException,
        is CallNotPermittedException,
        is BulkheadFullException,
        is IOException,
        -> ImageStorageUnavailableException("Object storage operation failed", error)

        else -> error
    }
