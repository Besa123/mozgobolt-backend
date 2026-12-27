/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media

import com.mozgobolt.core.domain.media.ClaimedMediaDeletionBatch
import com.mozgobolt.core.domain.media.IMAGE_STORAGE_KEY_MAX_LENGTH
import com.mozgobolt.core.domain.media.MediaDeletionFailure
import com.mozgobolt.core.domain.media.MediaDeletionOutboxItem
import com.mozgobolt.core.domain.media.MediaDeletionOutboxRepository
import java.time.Duration
import java.time.Instant
import java.util.UUID

internal class FakeMediaDeletionOutboxRepository(
    private var currentTime: Instant = Instant.parse("2026-01-01T00:00:00Z"),
) : MediaDeletionOutboxRepository {
    data class Entry(
        val id: Long,
        val storageKey: String,
        val attemptCount: Int = 0,
        val nextAttemptAt: Instant,
        val leaseUntil: Instant? = null,
        val leaseToken: String? = null,
        val failedAt: Instant? = null,
        val lastFailureType: String? = null,
    )

    val entries = mutableMapOf<Long, Entry>()
    val enqueuedKeys = mutableListOf<String>()
    private var nextId = 1L

    fun advanceByMillis(millis: Long) {
        currentTime = currentTime.plusMillis(millis)
    }

    override suspend fun currentDatabaseTime(): Instant = currentTime

    override suspend fun enqueue(storageKeys: List<String>) {
        val cleaned =
            storageKeys
                .map(String::trim)
                .filter(String::isNotBlank)
                .distinct()
        cleaned.forEach { key ->
            require(key.length <= IMAGE_STORAGE_KEY_MAX_LENGTH) {
                "Media deletion storage key exceeds max length ($IMAGE_STORAGE_KEY_MAX_LENGTH)"
            }
        }
        cleaned.forEach { key ->
            val id = nextId++
            enqueuedKeys += key
            entries[id] = Entry(id = id, storageKey = key, nextAttemptAt = currentTime)
        }
    }

    override suspend fun claimBatch(
        limit: Int,
        now: Instant,
        leaseDuration: Duration,
    ): ClaimedMediaDeletionBatch {
        require(limit > 0) { "Media deletion claim limit must be positive" }
        require(!leaseDuration.isZero && !leaseDuration.isNegative) {
            "Media deletion leaseDuration must be positive"
        }
        val candidates =
            entries.values
                .asSequence()
                .filter { entry ->
                    entry.failedAt == null &&
                        !entry.nextAttemptAt.isAfter(now) &&
                        (entry.leaseUntil == null || !entry.leaseUntil.isAfter(now))
                }.sortedWith(compareBy<Entry> { it.nextAttemptAt }.thenBy { it.id })
                .take(limit)
                .toList()
        if (candidates.isEmpty()) return ClaimedMediaDeletionBatch(leaseToken = "", items = emptyList())

        val token = UUID.randomUUID().toString()
        val leaseUntil = now.plus(leaseDuration)
        candidates.forEach { entry ->
            entries[entry.id] = entry.copy(leaseToken = token, leaseUntil = leaseUntil)
        }
        return ClaimedMediaDeletionBatch(
            leaseToken = token,
            items =
                candidates.map { entry ->
                    MediaDeletionOutboxItem(
                        id = entry.id,
                        storageKey = entry.storageKey,
                        attemptCount = entry.attemptCount,
                    )
                },
        )
    }

    override suspend fun deleteByIds(
        ids: List<Long>,
        leaseToken: String,
    ): Int {
        if (leaseToken.isBlank()) return 0
        return ids.count { id ->
            val entry = entries[id]
            if (entry != null && entry.leaseToken == leaseToken) {
                entries.remove(id) != null
            } else {
                false
            }
        }
    }

    override suspend fun recordFailures(
        failures: List<MediaDeletionFailure>,
        leaseToken: String,
        now: Instant,
        maxAttempts: Int,
    ) {
        require(maxAttempts > 0) { "Media deletion maxAttempts must be positive" }
        if (leaseToken.isBlank()) return
        failures.forEach { failure ->
            val entry = entries[failure.id] ?: return@forEach
            if (entry.failedAt != null || entry.leaseToken != leaseToken) return@forEach
            val nextAttempts = entry.attemptCount + 1
            entries[failure.id] =
                entry.copy(
                    attemptCount = nextAttempts,
                    nextAttemptAt = failure.nextAttemptAt,
                    leaseUntil = null,
                    leaseToken = null,
                    lastFailureType = failure.failureType.take(100),
                    failedAt = if (nextAttempts >= maxAttempts) now else null,
                )
        }
    }
}
