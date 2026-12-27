/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.data.repository

import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.core.database.deleteChunkedBatchByLongId
import com.mozgobolt.feature.proximityNotification.data.database.ProximityNotificationsTable
import com.mozgobolt.feature.proximityNotification.domain.ProximityChunkSequenceFence
import com.mozgobolt.feature.proximityNotification.domain.ProximityNotificationClaimResult
import com.mozgobolt.feature.proximityNotification.domain.ProximityNotificationRepository
import com.mozgobolt.feature.proximityNotification.domain.ProximityPointSequenceFence
import com.mozgobolt.feature.proximityNotification.domain.ProximitySequenceFence
import com.mozgobolt.feature.proximityNotification.domain.ProximitySequenceFenceUpdate
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertBatch
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertPoint
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityNotificationCandidate
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityNotificationRecord
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.updateReturning
import java.time.Instant

private const val MAX_LOCATION_IDS_PER_CLAIM_UPDATE = 500
private const val PROXIMITY_COOLDOWN_LOCK_NAMESPACE = 0x50524F58L

/**
 * Telemetry transitions use sequence-fenced batch claims and exits inside the caller's transaction.
 * [recordEntryAttempted] remains an unconditional state write for callers that already own that decision.
 */
class ProximityNotificationRepositoryI : ProximityNotificationRepository {
    private sealed interface SequenceFenceReservation {
        data class Accepted(
            val sequenceFence: ProximitySequenceFence,
        ) : SequenceFenceReservation

        data object Stale : SequenceFenceReservation
    }

    override suspend fun currentDatabaseTime(): Instant = PostgresDatabaseClock.now()

    override suspend fun find(
        buyerUserId: Long,
        savedLocationId: Long,
        vehicleId: Long,
    ): ProximityNotificationRecord? = findRow(buyerUserId, savedLocationId, vehicleId)?.toProximityNotificationRecord()

    override suspend fun recordEntryAttempted(
        buyerUserId: Long,
        savedLocationId: Long,
        vehicleId: Long,
        attemptedAt: Instant,
    ): ProximityNotificationRecord {
        val insertedCount =
            ProximityNotificationsTable
                .insertIgnore {
                    it[ProximityNotificationsTable.buyerUserId] = buyerUserId
                    it[ProximityNotificationsTable.savedLocationId] = savedLocationId
                    it[ProximityNotificationsTable.vehicleId] = vehicleId
                    it[ProximityNotificationsTable.currentlyInside] = true
                    it[ProximityNotificationsTable.lastAttemptedAt] = attemptedAt
                }.insertedCount
        val existing =
            findRow(buyerUserId, savedLocationId, vehicleId, forUpdate = true)
                ?: error("Notification row disappeared while recording an attempt")

        if (insertedCount == 0) {
            val updated =
                ProximityNotificationsTable.update(
                    where = { ProximityNotificationsTable.id eq existing[ProximityNotificationsTable.id] },
                ) {
                    it[ProximityNotificationsTable.currentlyInside] = true
                    it[ProximityNotificationsTable.lastAttemptedAt] = attemptedAt
                }
            check(updated == 1) { "Locked notification row was not updated" }
        }

        return existing
            .toProximityNotificationRecord()
            .copy(
                currentlyInside = true,
                lastAttemptedAt = attemptedAt,
            )
    }

    override suspend fun claimEntryNotifications(
        batch: ProximityAlertBatch,
        point: ProximityAlertPoint,
        candidates: List<ProximityNotificationCandidate>,
        attemptedAt: Instant,
        cooldownCutoff: Instant,
        sequenceFence: ProximitySequenceFence?,
    ): ProximityNotificationClaimResult {
        if (candidates.isEmpty()) return ProximityNotificationClaimResult.NoCandidates
        if (reserveSequenceFence(batch, point, sequenceFence) is SequenceFenceReservation.Stale) {
            return ProximityNotificationClaimResult.Stale
        }

        val claimedLocationIds = HashSet<Long>()
        val orderedCandidates =
            filterCandidatesByBuyerVehicleCooldown(
                vehicleId = batch.vehicleId,
                candidates = candidates,
                cooldownCutoff = cooldownCutoff,
            )
        if (orderedCandidates.isEmpty()) return ProximityNotificationClaimResult.Processed(emptySet())
        orderedCandidates.chunked(MAX_LOCATION_IDS_PER_CLAIM_UPDATE).forEach { chunk ->
            val inserted =
                ProximityNotificationsTable.batchInsert(
                    data = chunk,
                    ignore = true,
                    shouldReturnGeneratedValues = true,
                    useMultiRowValues = true,
                ) { candidate ->
                    this[ProximityNotificationsTable.buyerUserId] = candidate.buyerUserId
                    this[ProximityNotificationsTable.savedLocationId] = candidate.savedLocationId
                    this[ProximityNotificationsTable.vehicleId] = batch.vehicleId
                    this[ProximityNotificationsTable.currentlyInside] = true
                    this[ProximityNotificationsTable.lastAttemptedAt] = attemptedAt
                }
            val insertedLocationIds =
                inserted.mapTo(HashSet()) { it[ProximityNotificationsTable.savedLocationId] }
            claimedLocationIds.addAll(insertedLocationIds)

            val existingLocationIds =
                chunk
                    .map(ProximityNotificationCandidate::savedLocationId)
                    .filterNot(insertedLocationIds::contains)
            if (existingLocationIds.isNotEmpty()) {
                val updatedLocationIds =
                    ProximityNotificationsTable
                        .updateReturning(
                            returning = listOf(ProximityNotificationsTable.savedLocationId),
                            where = {
                                (ProximityNotificationsTable.vehicleId eq batch.vehicleId) and
                                    (ProximityNotificationsTable.savedLocationId inList existingLocationIds) and
                                    (
                                        (ProximityNotificationsTable.currentlyInside eq false) or
                                            (ProximityNotificationsTable.lastAttemptedAt lessEq cooldownCutoff)
                                    )
                            },
                        ) {
                            it[ProximityNotificationsTable.currentlyInside] = true
                            it[ProximityNotificationsTable.lastAttemptedAt] = attemptedAt
                        }.map { row -> row[ProximityNotificationsTable.savedLocationId] }
                claimedLocationIds.addAll(updatedLocationIds)
            }
        }
        return ProximityNotificationClaimResult.Processed(claimedLocationIds)
    }

    override suspend fun createChunkSequenceFence(
        batch: ProximityAlertBatch,
        points: List<ProximityAlertPoint>,
    ): ProximityChunkSequenceFence =
        ProximityChunkSequenceFence(
            batch = batch,
            points = points,
            transactionIdentity = TransactionManager.current(),
        )

    override suspend fun persistChunkSequenceFence(
        batch: ProximityAlertBatch,
        sequenceFence: ProximityChunkSequenceFence,
    ): Boolean {
        val transactionIdentity = TransactionManager.current()
        if (!sequenceFence.matches(batch, transactionIdentity)) return false

        val update = sequenceFence.pendingSequenceUpdate() ?: return true
        return persistSequenceFenceUpdate(batch, update)
    }

    override suspend fun markOutside(
        batch: ProximityAlertBatch,
        point: ProximityAlertPoint,
        savedLocationIds: Collection<Long>,
        sequenceFence: ProximitySequenceFence?,
    ): ProximitySequenceFence? {
        if (savedLocationIds.isEmpty()) return null
        val acceptedFence =
            when (val reservation = reserveSequenceFence(batch, point, sequenceFence)) {
                is SequenceFenceReservation.Accepted -> reservation.sequenceFence
                SequenceFenceReservation.Stale -> return null
            }

        ProximityNotificationsTable.update(
            where = {
                (ProximityNotificationsTable.vehicleId eq batch.vehicleId) and
                    (ProximityNotificationsTable.savedLocationId inList savedLocationIds) and
                    (ProximityNotificationsTable.currentlyInside eq true)
            },
        ) {
            it[ProximityNotificationsTable.currentlyInside] = false
        }
        return acceptedFence
    }

    private fun reserveSequenceFence(
        batch: ProximityAlertBatch,
        point: ProximityAlertPoint,
        sequenceFence: ProximitySequenceFence?,
    ): SequenceFenceReservation {
        val transactionIdentity = TransactionManager.current()
        val chunkFence =
            (sequenceFence as? ProximityChunkSequenceFence)
                ?.takeIf { it.matches(batch, transactionIdentity) }
        val pointFence =
            (sequenceFence as? ProximityPointSequenceFence)
                ?.takeIf { it.matches(batch, point, transactionIdentity) }
        return when {
            chunkFence != null -> {
                val canAdvance =
                    chunkFence.canProcess(point) &&
                        (
                            !chunkFence.isInitialSequenceFenceRequired ||
                                advanceProximitySequenceIfCurrent(batch, point)
                        )
                if (canAdvance) {
                    SequenceFenceReservation.Accepted(chunkFence)
                } else {
                    SequenceFenceReservation.Stale
                }
            }

            pointFence != null -> {
                SequenceFenceReservation.Accepted(pointFence)
            }

            advanceProximitySequenceIfCurrent(batch, point) -> {
                SequenceFenceReservation.Accepted(
                    ProximityPointSequenceFence(batch, point, transactionIdentity),
                )
            }

            else -> {
                SequenceFenceReservation.Stale
            }
        }
    }

    private fun persistSequenceFenceUpdate(
        batch: ProximityAlertBatch,
        update: ProximitySequenceFenceUpdate,
    ): Boolean =
        VehicleAssignmentsTable.update(
            where = {
                (VehicleAssignmentsTable.id eq batch.assignmentId) and
                    (VehicleAssignmentsTable.vehicleId eq batch.vehicleId) and
                    VehicleAssignmentsTable.endedAt.isNull() and
                    (VehicleAssignmentsTable.lastLocationSequence greaterEq batch.latestReservedLocationSequence) and
                    (VehicleAssignmentsTable.lastProximitySequence eq update.expectedSequence)
            },
        ) {
            it[VehicleAssignmentsTable.lastProximitySequence] = update.highestSuccessfulSequence
        } == 1

    private fun advanceProximitySequenceIfCurrent(
        batch: ProximityAlertBatch,
        point: ProximityAlertPoint,
    ): Boolean =
        // The assignment row is the shared serialization point for all nodes processing this shift.
        VehicleAssignmentsTable.update(
            where = {
                (VehicleAssignmentsTable.id eq batch.assignmentId) and
                    (VehicleAssignmentsTable.vehicleId eq batch.vehicleId) and
                    VehicleAssignmentsTable.endedAt.isNull() and
                    (VehicleAssignmentsTable.lastLocationSequence greaterEq batch.latestReservedLocationSequence) and
                    (VehicleAssignmentsTable.lastProximitySequence lessEq point.locationSequence)
            },
        ) {
            it[VehicleAssignmentsTable.lastProximitySequence] = point.locationSequence
        } == 1

    override suspend fun deleteForUserAndCompany(
        buyerUserId: Long,
        companyId: Long,
    ): Int {
        val companyVehicleIds =
            VehiclesTable
                .select(VehiclesTable.id)
                .where { VehiclesTable.companyId eq companyId }
        return ProximityNotificationsTable.deleteWhere {
            (ProximityNotificationsTable.buyerUserId eq buyerUserId) and
                (ProximityNotificationsTable.vehicleId inSubQuery companyVehicleIds)
        }
    }

    override suspend fun purgeOlderThan(
        cutoff: Instant,
        limit: Int,
    ): Int = purgeOlderThan(cutoff = cutoff, limit = limit, excludeUserIds = emptySet())

    override suspend fun purgeOlderThan(
        cutoff: Instant,
        limit: Int,
        excludeUserIds: Set<Long>,
    ): Int =
        deleteChunkedBatchByLongId(table = ProximityNotificationsTable, batchLimit = limit) {
            val base = ProximityNotificationsTable.lastAttemptedAt less cutoff
            if (excludeUserIds.isEmpty()) {
                base
            } else {
                base and (ProximityNotificationsTable.buyerUserId notInList excludeUserIds)
            }
        }

    private fun filterCandidatesByBuyerVehicleCooldown(
        vehicleId: Long,
        candidates: List<ProximityNotificationCandidate>,
        cooldownCutoff: Instant,
    ): List<ProximityNotificationCandidate> {
        val buyerIds = candidates.map(ProximityNotificationCandidate::buyerUserId).distinct()
        acquireBuyerVehicleCooldownLocks(buyerIds = buyerIds, vehicleId = vehicleId)
        val recentLocationsByBuyer = findRecentSavedLocationIdsByBuyer(buyerIds, vehicleId, cooldownCutoff)
        return candidates
            .sortedBy(ProximityNotificationCandidate::savedLocationId)
            .filter { candidate ->
                recentLocationsByBuyer[candidate.buyerUserId].orEmpty().all { it == candidate.savedLocationId }
            }.distinctBy(ProximityNotificationCandidate::buyerUserId)
    }

    @Suppress("CommandInjection") // Exposed Transaction.exec runs parameterized SQL, not an OS shell command.
    private fun acquireBuyerVehicleCooldownLocks(
        buyerIds: List<Long>,
        vehicleId: Long,
    ) {
        val sortedBuyerIds = buyerIds.distinct().sorted()
        if (sortedBuyerIds.isEmpty()) return
        TransactionManager.current().exec(
            stmt =
                "SELECT pg_advisory_xact_lock(" +
                    "hashtextextended('proximity_cooldown:' || u::text || ':' || ?::text, ?)" +
                    ") FROM unnest(?::bigint[]) AS u ORDER BY u",
            args =
                listOf(
                    LongColumnType() to vehicleId,
                    LongColumnType() to PROXIMITY_COOLDOWN_LOCK_NAMESPACE,
                    ArrayColumnType<Long, List<Long>>(LongColumnType()) to sortedBuyerIds,
                ),
            explicitStatementType = StatementType.SELECT,
        ) { resultSet ->
            while (resultSet.next()) {
                // Drain every lock row so PostgreSQL acquires all advisory locks in sorted order.
            }
        }
    }

    private fun findRecentSavedLocationIdsByBuyer(
        buyerIds: List<Long>,
        vehicleId: Long,
        cooldownCutoff: Instant,
    ): Map<Long, Set<Long>> =
        ProximityNotificationsTable
            .select(ProximityNotificationsTable.buyerUserId, ProximityNotificationsTable.savedLocationId)
            .where {
                (ProximityNotificationsTable.vehicleId eq vehicleId) and
                    (ProximityNotificationsTable.buyerUserId inList buyerIds) and
                    (ProximityNotificationsTable.lastAttemptedAt greater cooldownCutoff)
            }.groupBy(
                keySelector = { row -> row[ProximityNotificationsTable.buyerUserId] },
                valueTransform = { row -> row[ProximityNotificationsTable.savedLocationId] },
            ).mapValues { (_, ids) -> ids.toSet() }

    private fun findRow(
        buyerUserId: Long,
        savedLocationId: Long,
        vehicleId: Long,
        forUpdate: Boolean = false,
    ): ResultRow? =
        ProximityNotificationsTable
            .select(
                ProximityNotificationsTable.id,
                ProximityNotificationsTable.buyerUserId,
                ProximityNotificationsTable.savedLocationId,
                ProximityNotificationsTable.vehicleId,
                ProximityNotificationsTable.currentlyInside,
                ProximityNotificationsTable.lastAttemptedAt,
            ).where {
                (ProximityNotificationsTable.buyerUserId eq buyerUserId) and
                    (ProximityNotificationsTable.savedLocationId eq savedLocationId) and
                    (ProximityNotificationsTable.vehicleId eq vehicleId)
            }.let { query ->
                if (forUpdate) {
                    query.forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate()).singleOrNull()
                } else {
                    query.singleOrNull()
                }
            }

    private fun ResultRow.toProximityNotificationRecord() =
        ProximityNotificationRecord(
            id = this[ProximityNotificationsTable.id].value,
            buyerUserId = this[ProximityNotificationsTable.buyerUserId],
            savedLocationId = this[ProximityNotificationsTable.savedLocationId],
            vehicleId = this[ProximityNotificationsTable.vehicleId],
            currentlyInside = this[ProximityNotificationsTable.currentlyInside],
            lastAttemptedAt = this[ProximityNotificationsTable.lastAttemptedAt],
        )
}
