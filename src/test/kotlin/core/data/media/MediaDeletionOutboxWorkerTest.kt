/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media

import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.media.ImageStorageUnavailableException
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class MediaDeletionOutboxWorkerTest {
    @Test
    fun `worker deletes succeeded keys and retries partial failures with backoff until dead-lettered`() {
        runBlocking {
            val repository = FakeMediaDeletionOutboxRepository()
            repository.enqueue(listOf("vehicles/1/ok", "vehicles/1/stuck"))
            val failingKey = "vehicles/1/stuck"
            val storage =
                object : ImageStorage {
                    val deleted = mutableListOf<String>()

                    override suspend fun store(
                        key: String,
                        bytes: ByteArray,
                    ) = Unit

                    override suspend fun read(key: String): ByteArray? = null

                    override suspend fun deleteKeys(keys: List<String>): Set<String> {
                        deleted += keys.filterNot { it == failingKey }
                        return keys.filter { it == failingKey }.toSet()
                    }

                    override suspend fun deleteBestEffort(keys: List<String>) {
                        deleteKeys(keys)
                    }
                }
            val backgroundScope = ApplicationBackgroundScope()
            try {
                val worker =
                    MediaDeletionOutboxWorker(
                        outbox = repository,
                        imageStorage = storage,
                        tx = NoopTransactionalRunner(),
                        backgroundScope = backgroundScope,
                        pollInterval = 50.milliseconds,
                        maxAttempts = 3,
                        initialDelay = 0.milliseconds,
                        pollJitter = { 0.milliseconds },
                        retryDelayMillis = { attempt -> attempt * 1_000L },
                    )

                assertEquals(2, worker.processAvailableOnce())
                assertEquals(listOf("vehicles/1/ok"), storage.deleted)
                assertEquals(1, repository.entries.size)

                fun stuckEntry() = repository.entries.values.single()
                assertEquals(1, stuckEntry().attemptCount)
                assertNull(stuckEntry().failedAt)
                assertNull(stuckEntry().leaseToken)

                // Before retryDelay (1_000ms), nothing is claimed.
                repository.advanceByMillis(500)
                assertEquals(0, worker.processAvailableOnce())

                // Attempt 2 fails -> attemptCount becomes 2, still not quarantined.
                repository.advanceByMillis(500)
                assertEquals(1, worker.processAvailableOnce())
                assertEquals(2, stuckEntry().attemptCount)
                assertNull(stuckEntry().failedAt)

                // Attempt 3 fails -> attemptCount reaches maxAttempts=3 -> dead-lettered (failedAt != null).
                repository.advanceByMillis(2_000)
                assertEquals(1, worker.processAvailableOnce())
                assertEquals(3, stuckEntry().attemptCount)
                assertNotNull(stuckEntry().failedAt)

                // Quarantined row is never claimed again.
                repository.advanceByMillis(60_000)
                assertEquals(0, worker.processAvailableOnce())
            } finally {
                backgroundScope.cancelAndJoin()
            }
        }
    }

    @Test
    fun `worker schedules backoff for entire batch when storage throws ImageStorageUnavailableException`() {
        runBlocking {
            val repository = FakeMediaDeletionOutboxRepository()
            repository.enqueue(listOf("vehicles/1/a", "vehicles/1/b"))
            val storage =
                object : ImageStorage {
                    override suspend fun store(
                        key: String,
                        bytes: ByteArray,
                    ) = Unit

                    override suspend fun read(key: String): ByteArray? = null

                    override suspend fun deleteKeys(keys: List<String>): Set<String> =
                        throw ImageStorageUnavailableException("S3 outage")

                    override suspend fun deleteBestEffort(keys: List<String>) = Unit
                }
            val backgroundScope = ApplicationBackgroundScope()
            try {
                val worker =
                    MediaDeletionOutboxWorker(
                        outbox = repository,
                        imageStorage = storage,
                        tx = NoopTransactionalRunner(),
                        backgroundScope = backgroundScope,
                        pollInterval = 50.milliseconds,
                        maxAttempts = 10,
                        initialDelay = 0.milliseconds,
                        pollJitter = { 0.milliseconds },
                        retryDelayMillis = { 5_000L },
                    )

                assertEquals(2, worker.processAvailableOnce())
                assertEquals(2, repository.entries.size)
                assertTrue(repository.entries.values.all { it.attemptCount == 1 && it.failedAt == null })
                assertTrue(
                    repository.entries.values.all {
                        it.lastFailureType == "ImageStorageUnavailableException"
                    },
                )
            } finally {
                backgroundScope.cancelAndJoin()
            }
        }
    }
}
