/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.repository

import com.mozgobolt.core.database.DEFAULT_PURGE_BATCH_SIZE
import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.core.database.deleteChunkedBatchByLongId
import com.mozgobolt.core.database.drainChunkedDeletes
import com.mozgobolt.core.observability.currentCorrelationId
import com.mozgobolt.core.utility.functions.runSyncCatching
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationHistoryOutboxTable
import com.mozgobolt.feature.vehicleTracking.domain.ClaimedOutboxBatch
import com.mozgobolt.feature.vehicleTracking.domain.PendingOutboxTimestamps
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxPoint
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import io.github.oshai.kotlinlogging.KotlinLogging
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.min
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.notInSubQuery
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

private val logger = KotlinLogging.logger {}
private const val OUTBOX_MUTATION_BATCH_SIZE = 500
private const val MAX_OUTBOX_ROWS_PER_INSERT = 1_000
internal const val INVALID_IDEMPOTENCY_KEY_FAILURE = "INVALID_IDEMPOTENCY_KEY"

class VehicleLocationHistoryOutboxRepositoryI : VehicleLocationHistoryOutboxRepository {
    override suspend fun currentDatabaseTime(): Instant = PostgresDatabaseClock.now()

    override suspend fun enqueue(updates: List<VehicleLocationUpdate>) {
        if (updates.isEmpty()) return

        val databaseNow = currentDatabaseTime()
        val correlationId = currentCorrelationId()?.value
        updates.asSequence().chunked(MAX_OUTBOX_ROWS_PER_INSERT).forEach { batch ->
            VehicleLocationHistoryOutboxTable.batchInsert(
                data = batch,
                ignore = true,
                shouldReturnGeneratedValues = false,
                useMultiRowValues = true,
            ) { update ->
                this[VehicleLocationHistoryOutboxTable.vehicleId] = update.vehicleId
                this[VehicleLocationHistoryOutboxTable.vendorUserId] = update.vendorUserId
                this[VehicleLocationHistoryOutboxTable.assignmentId] =
                    checkNotNull(update.assignmentId) { "Persisted telemetry must reference its assignment" }
                this[VehicleLocationHistoryOutboxTable.latitude] = BigDecimal.valueOf(update.latitude)
                this[VehicleLocationHistoryOutboxTable.longitude] = BigDecimal.valueOf(update.longitude)
                this[VehicleLocationHistoryOutboxTable.recordedAt] = update.recordedAt
                this[VehicleLocationHistoryOutboxTable.receivedAt] = update.receivedAt
                this[VehicleLocationHistoryOutboxTable.locationSequence] = update.locationSequence
                this[VehicleLocationHistoryOutboxTable.cellId] = update.cellId.value
                this[VehicleLocationHistoryOutboxTable.idempotencyKey] = update.idempotencyKey.toString()
                this[VehicleLocationHistoryOutboxTable.createdAt] = databaseNow
                this[VehicleLocationHistoryOutboxTable.correlationId] = correlationId
                this[VehicleLocationHistoryOutboxTable.attemptCount] = 0
                this[VehicleLocationHistoryOutboxTable.nextAttemptAt] = databaseNow
            }
        }
    }

    override suspend fun claimBatch(
        now: Instant,
        limit: Int,
    ): ClaimedOutboxBatch {
        require(limit > 0) { "History outbox claim limit must be positive" }

        val rows =
            VehicleLocationHistoryOutboxTable
                .select(OUTBOX_CLAIM_COLUMNS)
                .where {
                    (VehicleLocationHistoryOutboxTable.nextAttemptAt lessEq now) and
                        VehicleLocationHistoryOutboxTable.failedAt.isNull()
                }.orderBy(
                    VehicleLocationHistoryOutboxTable.nextAttemptAt to SortOrder.ASC,
                    VehicleLocationHistoryOutboxTable.id to SortOrder.ASC,
                ).limit(limit)
                .forUpdate(
                    ForUpdateOption.PostgreSQL.ForUpdate(
                        mode = ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED,
                        VehicleLocationHistoryOutboxTable,
                    ),
                ).toList()
        return parseClaimedRows(rows, now)
    }

    override suspend fun claimByIds(
        ids: Collection<Long>,
        now: Instant,
    ): List<VehicleLocationHistoryOutboxPoint> {
        val distinctIds = ids.distinct()
        if (distinctIds.isEmpty()) return emptyList()
        return distinctIds.chunked(OUTBOX_MUTATION_BATCH_SIZE).flatMap { idBatch ->
            val rows =
                VehicleLocationHistoryOutboxTable
                    .select(OUTBOX_CLAIM_COLUMNS)
                    .where {
                        (VehicleLocationHistoryOutboxTable.id inList idBatch) and
                            (VehicleLocationHistoryOutboxTable.nextAttemptAt lessEq now) and
                            VehicleLocationHistoryOutboxTable.failedAt.isNull()
                    }.orderBy(VehicleLocationHistoryOutboxTable.id to SortOrder.ASC)
                    .forUpdate(
                        ForUpdateOption.PostgreSQL.ForUpdate(
                            mode = ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED,
                            VehicleLocationHistoryOutboxTable,
                        ),
                    ).toList()
            parseClaimedRows(rows, now).points
        }
    }

    private suspend fun parseClaimedRows(
        rows: List<ResultRow>,
        now: Instant,
    ): ClaimedOutboxBatch {
        val points = ArrayList<VehicleLocationHistoryOutboxPoint>(rows.size)
        var quarantinedCount = 0
        for (row in rows) {
            val id = row[VehicleLocationHistoryOutboxTable.id].value
            val parsedKey =
                runSyncCatching {
                    UUID.fromString(row[VehicleLocationHistoryOutboxTable.idempotencyKey])
                }.getOrNull()
            if (parsedKey != null) {
                points += row.toOutboxPoint(parsedKey)
                continue
            }
            if (markFailed(id = id, failedAt = now, failureType = INVALID_IDEMPOTENCY_KEY_FAILURE)) {
                quarantinedCount++
            }
            logger.warn {
                "Quarantined poisoned vehicle_location_history_outbox row id=$id with invalid idempotency_key"
            }
        }
        return ClaimedOutboxBatch(points = points, quarantinedCount = quarantinedCount)
    }

    override suspend fun deleteProcessed(ids: Collection<Long>): Int =
        ids.chunked(OUTBOX_MUTATION_BATCH_SIZE).sumOf { idBatch ->
            VehicleLocationHistoryOutboxTable.deleteWhere {
                VehicleLocationHistoryOutboxTable.id inList idBatch
            }
        }

    override suspend fun scheduleRetry(
        ids: Collection<Long>,
        nextAttemptAt: Instant,
        failureType: String,
    ): Int =
        ids.chunked(OUTBOX_MUTATION_BATCH_SIZE).sumOf { idBatch ->
            VehicleLocationHistoryOutboxTable.update(
                where = {
                    (VehicleLocationHistoryOutboxTable.id inList idBatch) and
                        VehicleLocationHistoryOutboxTable.failedAt.isNull()
                },
            ) {
                it[VehicleLocationHistoryOutboxTable.attemptCount] =
                    VehicleLocationHistoryOutboxTable.attemptCount + 1
                it[VehicleLocationHistoryOutboxTable.nextAttemptAt] = nextAttemptAt
                it[VehicleLocationHistoryOutboxTable.lastFailureType] = failureType
            }
        }

    override suspend fun markFailed(
        id: Long,
        failedAt: Instant,
        failureType: String,
    ): Boolean =
        VehicleLocationHistoryOutboxTable.update(
            where = {
                (VehicleLocationHistoryOutboxTable.id eq id) and
                    VehicleLocationHistoryOutboxTable.failedAt.isNull()
            },
        ) {
            it[VehicleLocationHistoryOutboxTable.failedAt] = failedAt
            it[VehicleLocationHistoryOutboxTable.lastFailureType] = failureType
        } == 1

    override suspend fun purgeOlderThanBatch(
        cutoff: Instant,
        limit: Int,
    ): Int = purgeOlderThanBatch(cutoff = cutoff, limit = limit, excludeUserIds = emptySet())

    override suspend fun purgeOlderThanBatch(
        cutoff: Instant,
        limit: Int,
        excludeUserIds: Set<Long>,
        excludeVehicleIds: Set<Long>,
        excludeCompanyIds: Set<Long>,
    ): Int {
        val staleAssignments =
            VehicleAssignmentsTable
                .select(VehicleAssignmentsTable.id)
                .where {
                    VehicleAssignmentsTable.endedAt.isNotNull() and
                        (VehicleAssignmentsTable.endedAt less cutoff)
                }

        return deleteChunkedBatchByLongId(table = VehicleLocationHistoryOutboxTable, batchLimit = limit) {
            var condition: Op<Boolean> = VehicleLocationHistoryOutboxTable.assignmentId inSubQuery staleAssignments
            if (excludeUserIds.isNotEmpty()) {
                condition = condition and (VehicleLocationHistoryOutboxTable.vendorUserId notInList excludeUserIds)
            }
            if (excludeVehicleIds.isNotEmpty()) {
                condition = condition and (VehicleLocationHistoryOutboxTable.vehicleId notInList excludeVehicleIds)
            }
            if (excludeCompanyIds.isNotEmpty()) {
                val heldCompanyVehicles =
                    VehiclesTable
                        .select(VehiclesTable.id)
                        .where { VehiclesTable.companyId inList excludeCompanyIds }
                condition =
                    condition and (VehicleLocationHistoryOutboxTable.vehicleId notInSubQuery heldCompanyVehicles)
            }
            condition
        }
    }

    override suspend fun purgeOlderThan(cutoff: Instant): Int =
        drainChunkedDeletes(DEFAULT_PURGE_BATCH_SIZE) {
            purgeOlderThanBatch(cutoff = cutoff, limit = DEFAULT_PURGE_BATCH_SIZE)
        }

    override suspend fun deleteByAssignmentId(assignmentId: Long): Int =
        drainChunkedDeletes(DEFAULT_PURGE_BATCH_SIZE) {
            deleteChunkedBatchByLongId(
                table = VehicleLocationHistoryOutboxTable,
                batchLimit = DEFAULT_PURGE_BATCH_SIZE,
            ) {
                VehicleLocationHistoryOutboxTable.assignmentId eq assignmentId
            }
        }

    override suspend fun findOldestPendingTimestamps(): PendingOutboxTimestamps? {
        val oldestCreatedAt = VehicleLocationHistoryOutboxTable.createdAt.min()
        val oldestRecordedAt = VehicleLocationHistoryOutboxTable.recordedAt.min()
        val row =
            VehicleLocationHistoryOutboxTable
                .select(oldestCreatedAt, oldestRecordedAt)
                .where { VehicleLocationHistoryOutboxTable.failedAt.isNull() }
                .singleOrNull()
        val createdAt = row?.get(oldestCreatedAt)
        val recordedAt = row?.get(oldestRecordedAt)
        return if (createdAt != null && recordedAt != null) {
            PendingOutboxTimestamps(
                oldestCreatedAt = createdAt,
                oldestRecordedAt = recordedAt,
            )
        } else {
            null
        }
    }

    override suspend fun findExistingIdempotencyKeys(keys: Set<UUID>): Set<UUID> {
        if (keys.isEmpty()) return emptySet()
        val keyStrings = keys.map(UUID::toString)
        return VehicleLocationHistoryOutboxTable
            .select(VehicleLocationHistoryOutboxTable.idempotencyKey)
            .where { VehicleLocationHistoryOutboxTable.idempotencyKey inList keyStrings }
            .mapTo(HashSet()) { row -> UUID.fromString(row[VehicleLocationHistoryOutboxTable.idempotencyKey]) }
    }

    private companion object {
        val OUTBOX_CLAIM_COLUMNS =
            listOf(
                VehicleLocationHistoryOutboxTable.id,
                VehicleLocationHistoryOutboxTable.vehicleId,
                VehicleLocationHistoryOutboxTable.vendorUserId,
                VehicleLocationHistoryOutboxTable.assignmentId,
                VehicleLocationHistoryOutboxTable.latitude,
                VehicleLocationHistoryOutboxTable.longitude,
                VehicleLocationHistoryOutboxTable.recordedAt,
                VehicleLocationHistoryOutboxTable.receivedAt,
                VehicleLocationHistoryOutboxTable.locationSequence,
                VehicleLocationHistoryOutboxTable.cellId,
                VehicleLocationHistoryOutboxTable.idempotencyKey,
                VehicleLocationHistoryOutboxTable.correlationId,
                VehicleLocationHistoryOutboxTable.attemptCount,
            )
    }
}

private fun ResultRow.toOutboxPoint(idempotencyKey: UUID): VehicleLocationHistoryOutboxPoint =
    VehicleLocationHistoryOutboxPoint(
        id = this[VehicleLocationHistoryOutboxTable.id].value,
        update =
            VehicleLocationUpdate(
                vehicleId = this[VehicleLocationHistoryOutboxTable.vehicleId],
                vendorUserId = this[VehicleLocationHistoryOutboxTable.vendorUserId],
                latitude = this[VehicleLocationHistoryOutboxTable.latitude].toDouble(),
                longitude = this[VehicleLocationHistoryOutboxTable.longitude].toDouble(),
                recordedAt = this[VehicleLocationHistoryOutboxTable.recordedAt],
                cellId = CellId(this[VehicleLocationHistoryOutboxTable.cellId]),
                assignmentId = this[VehicleLocationHistoryOutboxTable.assignmentId],
                idempotencyKey = idempotencyKey,
                locationSequence = this[VehicleLocationHistoryOutboxTable.locationSequence],
                receivedAt = this[VehicleLocationHistoryOutboxTable.receivedAt],
            ),
        attemptCount = this[VehicleLocationHistoryOutboxTable.attemptCount],
        correlationId = this[VehicleLocationHistoryOutboxTable.correlationId],
    )
