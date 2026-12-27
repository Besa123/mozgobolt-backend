/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media

import com.mozgobolt.core.domain.media.IMAGE_STORAGE_KEY_MAX_LENGTH
import com.mozgobolt.core.domain.media.MediaDeletionFailure
import com.mozgobolt.core.domain.media.MediaDeletionOutboxRepository
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Shared Design-by-Contract LSP suite for [MediaDeletionOutboxRepository] implementations. */
abstract class MediaDeletionOutboxRepositoryContractTest {
    protected abstract fun createRepository(): MediaDeletionOutboxRepository

    @Test
    fun `enqueue, claimBatch, and deleteByIds respect lease tokens and prevent double-claim`() {
        runBlocking {
            val repo = createRepository()
            val key = "vehicles/${UUID.randomUUID()}"
            val now = repo.currentDatabaseTime()
            repo.enqueue(listOf(key))

            val claimed = repo.claimBatch(limit = 10, now = now, leaseDuration = Duration.ofMinutes(1))
            assertEquals(1, claimed.items.size)
            assertEquals(key, claimed.items.single().storageKey)
            assertTrue(claimed.leaseToken.isNotBlank())

            // Active lease prevents immediate re-claim.
            val secondClaim = repo.claimBatch(limit = 10, now = now, leaseDuration = Duration.ofMinutes(1))
            assertTrue(secondClaim.items.isEmpty())

            // Wrong lease token cannot delete; matching lease token deletes cleanly.
            val itemIds = claimed.items.map { it.id }
            assertEquals(0, repo.deleteByIds(itemIds, leaseToken = "wrong-${UUID.randomUUID()}"))
            assertEquals(1, repo.deleteByIds(itemIds, leaseToken = claimed.leaseToken))
        }
    }

    @Test
    fun `preconditions reject oversized keys and non-positive limits, leases, or maxAttempts`() {
        runBlocking {
            val repo = createRepository()
            val now = repo.currentDatabaseTime()
            val oversizedKey = "k".repeat(IMAGE_STORAGE_KEY_MAX_LENGTH + 1)

            assertFailsWith<IllegalArgumentException> { repo.enqueue(listOf(oversizedKey)) }
            assertFailsWith<IllegalArgumentException> {
                repo.claimBatch(limit = 0, now = now, leaseDuration = Duration.ofSeconds(10))
            }
            assertFailsWith<IllegalArgumentException> {
                repo.claimBatch(limit = 1, now = now, leaseDuration = Duration.ZERO)
            }
            assertFailsWith<IllegalArgumentException> {
                repo.recordFailures(
                    failures = listOf(MediaDeletionFailure(id = 1L, nextAttemptAt = now, failureType = "IO")),
                    leaseToken = "lease",
                    now = now,
                    maxAttempts = 0,
                )
            }
        }
    }
}

class FakeMediaDeletionOutboxRepositoryContractTest : MediaDeletionOutboxRepositoryContractTest() {
    override fun createRepository(): MediaDeletionOutboxRepository = FakeMediaDeletionOutboxRepository()
}
