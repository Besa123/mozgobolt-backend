/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.media

import com.mozgobolt.core.data.media.database.MediaDeletionOutboxTable
import com.mozgobolt.core.domain.media.MediaDeletionFailure
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaDeletionOutboxRealDatabaseTest {
    @Test
    fun `enqueue, claimBatch with SKIP LOCKED, lease fencing, and quarantine work against PostgreSQL`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = MediaDeletionOutboxRepositoryI()

            tx.transactional {
                repository.enqueue(listOf("vehicles/1/a", "vehicles/1/b", "  ", "vehicles/1/a"))
            }

            val firstClaimEntered = CompletableDeferred<Unit>()
            val releaseFirstClaim = CompletableDeferred<Unit>()
            val leaseDuration = Duration.ofSeconds(10)

            val (firstBatch, secondBatch) =
                coroutineScope {
                    val first =
                        async(Dispatchers.IO) {
                            tx.transactional {
                                val now = repository.currentDatabaseTime().plusSeconds(1)
                                val claimed =
                                    repository.claimBatch(limit = 1, now = now, leaseDuration = leaseDuration)
                                firstClaimEntered.complete(Unit)
                                releaseFirstClaim.await()
                                claimed
                            }
                        }
                    withTimeout(5_000) { firstClaimEntered.await() }
                    val second =
                        async(Dispatchers.IO) {
                            tx.transactional {
                                val now = repository.currentDatabaseTime().plusSeconds(1)
                                repository.claimBatch(limit = 10, now = now, leaseDuration = leaseDuration)
                            }
                        }
                    val secondClaimed = second.await()
                    releaseFirstClaim.complete(Unit)
                    first.await() to secondClaimed
                }

            assertEquals(1, firstBatch.items.size)
            assertEquals(1, secondBatch.items.size)
            val firstId = firstBatch.items.single().id
            val secondId = secondBatch.items.single().id
            assertNotEquals(firstId, secondId, "SKIP LOCKED must return disjoint rows")

            // Delete first row with its valid lease token.
            val deletedFirst =
                tx.transactional {
                    repository.deleteByIds(listOf(firstId), firstBatch.leaseToken)
                }
            assertEquals(1, deletedFirst)

            // Before leaseUntil expires, another worker cannot claim secondId.
            val midLeaseTime = tx.transactional { repository.currentDatabaseTime().plusSeconds(5) }
            val duringLeaseClaim =
                tx.transactional {
                    repository.claimBatch(limit = 10, now = midLeaseTime, leaseDuration = leaseDuration)
                }
            assertTrue(duringLeaseClaim.items.isEmpty(), "active lease must block concurrent claim")

            // After leaseUntil expires, TX2 reclaims secondId with a new lease token.
            val expiredLeaseTime = midLeaseTime.plusSeconds(10)
            val reclaimedBatch =
                tx.transactional {
                    repository.claimBatch(limit = 10, now = expiredLeaseTime, leaseDuration = leaseDuration)
                }
            assertEquals(listOf(secondId), reclaimedBatch.items.map { it.id })
            assertNotEquals(secondBatch.leaseToken, reclaimedBatch.leaseToken)

            // Stale lease token from secondBatch cannot delete or recordFailures on reclaimed row.
            val staleDeleted =
                tx.transactional {
                    repository.deleteByIds(listOf(secondId), secondBatch.leaseToken)
                }
            assertEquals(0, staleDeleted, "stale lease token must not delete reclaimed row")

            val futureRetry = expiredLeaseTime.plusSeconds(3_600)
            tx.transactional {
                repository.recordFailures(
                    failures =
                        listOf(
                            MediaDeletionFailure(
                                id = secondId,
                                nextAttemptAt = futureRetry,
                                failureType = "StaleWorkerFailure",
                            ),
                        ),
                    leaseToken = secondBatch.leaseToken,
                    now = expiredLeaseTime,
                    maxAttempts = 2,
                )
            }
            val rowAfterStaleFailure =
                tx.transactional {
                    MediaDeletionOutboxTable
                        .selectAll()
                        .where { MediaDeletionOutboxTable.id eq secondId }
                        .single()
                }
            assertEquals(0, rowAfterStaleFailure[MediaDeletionOutboxTable.attemptCount])
            assertEquals(reclaimedBatch.leaseToken, rowAfterStaleFailure[MediaDeletionOutboxTable.leaseToken])

            // Valid reclaimed lease token records failure #1 (attemptCount -> 1, lease cleared).
            tx.transactional {
                repository.recordFailures(
                    failures =
                        listOf(
                            MediaDeletionFailure(
                                id = secondId,
                                nextAttemptAt = futureRetry,
                                failureType = "ImageStorageUnavailableException",
                            ),
                        ),
                    leaseToken = reclaimedBatch.leaseToken,
                    now = expiredLeaseTime,
                    maxAttempts = 2,
                )
            }
            val beforeBackoff =
                tx.transactional {
                    repository.claimBatch(
                        limit = 10,
                        now = expiredLeaseTime.plusSeconds(10),
                        leaseDuration = leaseDuration,
                    )
                }
            assertTrue(beforeBackoff.items.isEmpty(), "row scheduled for future retry must not be claimed early")

            val rowAfterFirstFailure =
                tx.transactional {
                    MediaDeletionOutboxTable
                        .selectAll()
                        .where { MediaDeletionOutboxTable.id eq secondId }
                        .single()
                }
            assertEquals(1, rowAfterFirstFailure[MediaDeletionOutboxTable.attemptCount])
            assertNull(rowAfterFirstFailure[MediaDeletionOutboxTable.failedAt])
            assertNull(rowAfterFirstFailure[MediaDeletionOutboxTable.leaseToken])
            assertNull(rowAfterFirstFailure[MediaDeletionOutboxTable.leaseUntil])
            assertEquals(
                "ImageStorageUnavailableException",
                rowAfterFirstFailure[MediaDeletionOutboxTable.lastFailureType],
            )

            // After backoff elapses, reclaim and fail a second time -> dead-lettered.
            val retryClaim =
                tx.transactional {
                    repository.claimBatch(
                        limit = 10,
                        now = futureRetry.plusSeconds(1),
                        leaseDuration = leaseDuration,
                    )
                }
            assertEquals(listOf(secondId), retryClaim.items.map { it.id })
            tx.transactional {
                repository.recordFailures(
                    failures =
                        listOf(
                            MediaDeletionFailure(
                                id = secondId,
                                nextAttemptAt = Instant.now().minusSeconds(1),
                                failureType = "PermanentFailure",
                            ),
                        ),
                    leaseToken = retryClaim.leaseToken,
                    now = futureRetry.plusSeconds(1),
                    maxAttempts = 2,
                )
            }
            val rowAfterDeadLetter =
                tx.transactional {
                    MediaDeletionOutboxTable
                        .selectAll()
                        .where { MediaDeletionOutboxTable.id eq secondId }
                        .single()
                }
            assertEquals(2, rowAfterDeadLetter[MediaDeletionOutboxTable.attemptCount])
            assertNotNull(rowAfterDeadLetter[MediaDeletionOutboxTable.failedAt])

            val afterDeadLetter =
                tx.transactional {
                    repository.claimBatch(
                        limit = 10,
                        now = futureRetry.plusSeconds(60),
                        leaseDuration = leaseDuration,
                    )
                }
            assertTrue(afterDeadLetter.items.isEmpty(), "quarantined rows must never be reclaimed")
        }
    }
}
