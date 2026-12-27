/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.domain

import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertBatch
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertPoint
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityNotificationCandidate
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityNotificationRecord
import java.time.Instant

/** Persistence operations for vehicle-entry notification state and cooldowns. */
interface ProximityNotificationRepository {
    /** Returns PostgreSQL's authoritative time within the caller's active transaction. */
    suspend fun currentDatabaseTime(): Instant

    /** Finds the notification state for a buyer, saved location, and vehicle. */
    suspend fun find(
        buyerUserId: Long,
        savedLocationId: Long,
        vehicleId: Long,
    ): ProximityNotificationRecord?

    /**
     * Unconditionally records an attempted notification for this triple. The timestamp is an
     * attempt time, not proof of push delivery. Telemetry-driven eligibility checks use the
     * sequence-fenced [claimEntryNotifications] operation.
     */
    suspend fun recordEntryAttempted(
        buyerUserId: Long,
        savedLocationId: Long,
        vehicleId: Long,
        attemptedAt: Instant,
    ): ProximityNotificationRecord

    /**
     * Atomically claims a bounded batch of entry reminders. Returns saved-location IDs that are new,
     * outside, or past cooldown; currently-inside locations still within cooldown are omitted.
     *
     * The caller owns the transaction and may send pushes only after it commits. The claim is a
     * no-op unless [batch]'s assignment is still active, its reserved sequence is still current,
     * and [point] is not older than the last proximity point processed for that assignment. The
     * caller passes a [point] from [batch]. Equal sequences are allowed so one point can update
     * outside and inside candidates separately. For a nonempty [candidates] list, a successfully
     * completed claim advances the sequence fence even when cooldown suppresses all notifications.
     * A stale point or empty candidate list is reported distinctly and does not advance a chunk
     * fence. [sequenceFence] may reuse a successful [markOutside] fence for the same batch and
     * point in this same transaction.
     */
    suspend fun claimEntryNotifications(
        batch: ProximityAlertBatch,
        point: ProximityAlertPoint,
        candidates: List<ProximityNotificationCandidate>,
        attemptedAt: Instant,
        cooldownCutoff: Instant,
        sequenceFence: ProximitySequenceFence? = null,
    ): ProximityNotificationClaimResult

    /**
     * Creates one transaction-local fence for a nonempty, ordered subset of [batch]'s points.
     * Call once per state chunk, use it sequentially, and only call
     * [persistChunkSequenceFence] after all per-point savepoints have completed.
     */
    suspend fun createChunkSequenceFence(
        batch: ProximityAlertBatch,
        points: List<ProximityAlertPoint>,
    ): ProximityChunkSequenceFence

    /**
     * Persists the highest successfully processed point for [sequenceFence]. Returns `false` when
     * the fence does not belong to this [batch] and transaction, or its assignment row no longer
     * matches. The caller must roll back the owning transaction when this returns `false`.
     */
    suspend fun persistChunkSequenceFence(
        batch: ProximityAlertBatch,
        sequenceFence: ProximityChunkSequenceFence,
    ): Boolean

    /**
     * Marks every record of [vehicleId] at one of [savedLocationIds] that is still inside as no
     * longer inside, in a single statement, without touching
     * [ProximityNotificationRecord.lastAttemptedAt] — so the next entry is judged against the last
     * attempt, not when the vehicle happened to leave. Records that are already outside, or that
     * do not exist yet, are left alone (nothing to mark), and an empty [savedLocationIds] does not
     * touch the database. For a nonempty collection and a current batch, a successful operation
     * advances its sequence fence even if no notification row matches, preventing an older point
     * from creating stale state later. Returns a reusable fence when the point is current, or
     * `null` when the candidate set is empty or the point is stale. The token is valid only within
     * this same caller-owned transaction.
     * When a matching [ProximityChunkSequenceFence] is supplied, a successful call returns that
     * exact token; the caller records the point only after its savepoint releases.
     *
     * One set-based notification update covers all locations. The caller owns the transaction and
     * passes a [point] from [batch]. The mutation is a no-op unless [batch]'s assignment and
     * sequence are still current.
     */
    suspend fun markOutside(
        batch: ProximityAlertBatch,
        point: ProximityAlertPoint,
        savedLocationIds: Collection<Long>,
        sequenceFence: ProximitySequenceFence? = null,
    ): ProximitySequenceFence?

    /** Removes notification state for a buyer and company and returns the number removed. */
    suspend fun deleteForUserAndCompany(
        buyerUserId: Long,
        companyId: Long,
    ): Int

    /** Deletes up to [limit] stale notification state rows older than [cutoff]. */
    suspend fun purgeOlderThan(
        cutoff: Instant,
        limit: Int = 1_000,
    ): Int = 0

    /**
     * Deletes up to [limit] stale notification state rows older than [cutoff] while excluding
     * [excludeUserIds] under active legal holds.
     */
    suspend fun purgeOlderThan(
        cutoff: Instant,
        limit: Int,
        excludeUserIds: Set<Long>,
    ): Int =
        if (excludeUserIds.isEmpty()) {
            purgeOlderThan(cutoff = cutoff, limit = limit)
        } else {
            throw UnsupportedOperationException(
                "This ProximityNotificationRepository does not support legal-hold user exclusions",
            )
        }
}

/** A sequence-fence token scoped to one caller-owned transaction. */
sealed interface ProximitySequenceFence

/**
 * Proof that [batch]'s [point] sequence fence was acquired in the current transaction.
 * Reuse it only in that transaction; the database row lock is what makes the proof valid.
 */
class ProximityPointSequenceFence internal constructor(
    private val batch: ProximityAlertBatch,
    private val point: ProximityAlertPoint,
    private val transactionIdentity: Any,
) : ProximitySequenceFence {
    internal fun matches(
        batch: ProximityAlertBatch,
        point: ProximityAlertPoint,
        transactionIdentity: Any,
    ): Boolean =
        this.batch === batch &&
            this.point == point &&
            this.transactionIdentity === transactionIdentity
}

/**
 * Transaction-local progress for one point chunk. The assignment row is locked on the first
 * accepted operation; [recordProcessed] is called by the service only after that operation's
 * savepoint has been released successfully.
 */
class ProximityChunkSequenceFence internal constructor(
    private val batch: ProximityAlertBatch,
    points: List<ProximityAlertPoint>,
    private val transactionIdentity: Any,
) : ProximitySequenceFence {
    private val chunkPoints = points.toSet()

    private sealed interface Progress {
        data object Unstarted : Progress

        data class Started(
            val firstPersistedSequence: Long,
            val highestSuccessfulSequence: Long,
        ) : Progress
    }

    private var progress: Progress = Progress.Unstarted

    internal val isInitialSequenceFenceRequired: Boolean
        get() = progress is Progress.Unstarted

    internal fun matches(
        batch: ProximityAlertBatch,
        transactionIdentity: Any,
    ): Boolean =
        this.batch === batch &&
            this.transactionIdentity === transactionIdentity

    internal fun canProcess(point: ProximityAlertPoint): Boolean {
        if (point !in chunkPoints) return false

        return when (val currentProgress = progress) {
            Progress.Unstarted -> true
            is Progress.Started -> point.locationSequence >= currentProgress.highestSuccessfulSequence
        }
    }

    internal fun recordProcessed(point: ProximityAlertPoint) {
        check(canProcess(point)) { "Only an eligible chunk point can advance its sequence fence" }
        progress =
            when (val currentProgress = progress) {
                Progress.Unstarted -> {
                    Progress.Started(
                        firstPersistedSequence = point.locationSequence,
                        highestSuccessfulSequence = point.locationSequence,
                    )
                }

                is Progress.Started -> {
                    currentProgress.copy(
                        highestSuccessfulSequence =
                            maxOf(currentProgress.highestSuccessfulSequence, point.locationSequence),
                    )
                }
            }
    }

    internal fun pendingSequenceUpdate(): ProximitySequenceFenceUpdate? =
        when (val currentProgress = progress) {
            Progress.Unstarted -> {
                null
            }

            is Progress.Started -> {
                currentProgress
                    .takeIf { it.highestSuccessfulSequence > it.firstPersistedSequence }
                    ?.let {
                        ProximitySequenceFenceUpdate(
                            expectedSequence = it.firstPersistedSequence,
                            highestSuccessfulSequence = it.highestSuccessfulSequence,
                        )
                    }
            }
        }
}

internal data class ProximitySequenceFenceUpdate(
    val expectedSequence: Long,
    val highestSuccessfulSequence: Long,
)

/** Result of an atomic entry-notification claim. */
sealed interface ProximityNotificationClaimResult {
    /** The saved-location ids claimed as currently inside the vehicle's radius. */
    val claimedLocationIds: Set<Long>

    /** The candidate set was empty, so no sequence or notification state was changed. */
    data object NoCandidates : ProximityNotificationClaimResult {
        override val claimedLocationIds: Set<Long> = emptySet()
    }

    /** The assignment reservation or point sequence was stale, so no notification state changed. */
    data object Stale : ProximityNotificationClaimResult {
        override val claimedLocationIds: Set<Long> = emptySet()
    }

    /**
     * The point passed its sequence fence and the claim completed. The set may be empty when
     * cooldown suppressed every candidate.
     */
    data class Processed(
        override val claimedLocationIds: Set<Long>,
    ) : ProximityNotificationClaimResult
}
