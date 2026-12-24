/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.repository

import com.mozgobolt.core.database.DEFAULT_PURGE_BATCH_SIZE
import com.mozgobolt.core.database.InstantTimestamptzColumnType
import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.core.database.drainChunkedDeletes
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleTracking.data.database.UserLocationErasureQueueTable
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationHistoryOutboxTable
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationsTable
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationRepository
import com.mozgobolt.feature.vehicleTracking.domain.liveLocationCutoff
import com.mozgobolt.feature.vehicleTracking.domain.model.ActiveVehicleLocationAssignmentSnapshot
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoBounds
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationStateSnapshot
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.service.H3CellIndexer
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.UUID

private val MIN_PERSISTABLE_TIMESTAMP = Instant.parse("0001-01-01T00:00:00Z")
private val MAX_PERSISTABLE_TIMESTAMP = Instant.parse("+294275-12-31T23:59:59.999999Z")
private const val MAX_HISTORY_ROWS_PER_INSERT = 1_000
private val IDEMPOTENCY_KEY_PRUNING_WINDOW: Duration = Duration.ofHours(24)

private data class AssignmentReference(
    val vehicleId: Long,
    val vendorUserId: Long,
    val startedAt: Instant,
    val endedAt: Instant?,
)

class VehicleLocationRepositoryI : VehicleLocationRepository {
    override suspend fun findLiveStateSnapshot(staleAfter: Duration): VehicleLocationStateSnapshot {
        val asOf = PostgresDatabaseClock.now()
        val cutoff = liveLocationCutoff(asOf, staleAfter)

        val activeAssignments = activeLocationAssignments()
        val activeAssignmentsById = activeAssignments.associateBy(ActiveVehicleLocationAssignmentSnapshot::assignmentId)
        val latestAssignmentIdsByVehicle = latestAssignmentIdsByVehicle()
        val latestLocations =
            mergeLatestLocations(
                persistedLocations = latestLocations(cutoff, asOf, activeAssignmentsById),
                stagedLocations = latestOutboxLocations(cutoff, asOf, activeAssignmentsById),
            )

        return VehicleLocationStateSnapshot(
            activeAssignments = activeAssignments,
            latestLocations = latestLocations,
            latestAssignmentIdsByVehicle = latestAssignmentIdsByVehicle,
        )
    }

    private fun latestAssignmentIdsByVehicle() =
        VehicleAssignmentsTable
            .select(VehicleAssignmentsTable.vehicleId, VehicleAssignmentsTable.id)
            .withDistinctOn(VehicleAssignmentsTable.vehicleId)
            .orderBy(
                VehicleAssignmentsTable.vehicleId to SortOrder.ASC,
                VehicleAssignmentsTable.id to SortOrder.DESC,
            ).associate { row ->
                row[VehicleAssignmentsTable.vehicleId] to row[VehicleAssignmentsTable.id].value
            }

    private fun activeLocationAssignments() =
        VehicleAssignmentsTable
            .select(
                VehicleAssignmentsTable.id,
                VehicleAssignmentsTable.vehicleId,
                VehicleAssignmentsTable.vendorUserId,
                VehicleAssignmentsTable.startedAt,
                VehicleAssignmentsTable.locationSharingConsentedAt,
                VehicleAssignmentsTable.lastLocationSequence,
            ).where { VehicleAssignmentsTable.endedAt.isNull() }
            .map { row ->
                ActiveVehicleLocationAssignmentSnapshot(
                    vehicleId = row[VehicleAssignmentsTable.vehicleId],
                    assignmentId = row[VehicleAssignmentsTable.id].value,
                    vendorUserId = row[VehicleAssignmentsTable.vendorUserId],
                    startedAt = row[VehicleAssignmentsTable.startedAt],
                    sharesLocationWithCustomers = row[VehicleAssignmentsTable.locationSharingConsentedAt] != null,
                    lastLocationSequence = row[VehicleAssignmentsTable.lastLocationSequence],
                )
            }

    private fun latestLocations(
        cutoff: Instant,
        asOf: Instant,
        activeAssignmentsById: Map<Long, ActiveVehicleLocationAssignmentSnapshot>,
    ): List<VehicleLocationUpdate> {
        if (activeAssignmentsById.values.none(ActiveVehicleLocationAssignmentSnapshot::sharesLocationWithCustomers)) {
            return emptyList()
        }

        val activeConsentedAssignments =
            VehicleAssignmentsTable
                .select(VehicleAssignmentsTable.id)
                .where {
                    VehicleAssignmentsTable.endedAt.isNull() and
                        VehicleAssignmentsTable.locationSharingConsentedAt.isNotNull()
                }
        return VehicleLocationsTable
            .select(
                VehicleLocationsTable.id,
                VehicleLocationsTable.vehicleId,
                VehicleLocationsTable.vendorUserId,
                VehicleLocationsTable.assignmentId,
                VehicleLocationsTable.latitude,
                VehicleLocationsTable.longitude,
                VehicleLocationsTable.recordedAt,
                VehicleLocationsTable.receivedAt,
                VehicleLocationsTable.locationSequence,
                VehicleLocationsTable.cellId,
                VehicleLocationsTable.idempotencyKey,
            ).where {
                (VehicleLocationsTable.assignmentId inSubQuery activeConsentedAssignments) and
                    (VehicleLocationsTable.recordedAt greaterEq cutoff) and
                    (VehicleLocationsTable.receivedAt greaterEq cutoff) and
                    (VehicleLocationsTable.receivedAt lessEq asOf)
            }.withDistinctOn(VehicleLocationsTable.assignmentId)
            .orderBy(
                VehicleLocationsTable.assignmentId to SortOrder.ASC,
                VehicleLocationsTable.recordedAt to SortOrder.DESC,
                VehicleLocationsTable.locationSequence to SortOrder.DESC,
                VehicleLocationsTable.id to SortOrder.DESC,
            ).map { row -> row.toLiveLocationUpdate(activeAssignmentsById) }
            .filter { update ->
                update.recordedAt >= activeAssignmentsById.getValue(checkNotNull(update.assignmentId)).startedAt
            }
    }

    private fun latestOutboxLocations(
        cutoff: Instant,
        asOf: Instant,
        activeAssignmentsById: Map<Long, ActiveVehicleLocationAssignmentSnapshot>,
    ): List<VehicleLocationUpdate> {
        if (activeAssignmentsById.values.none(ActiveVehicleLocationAssignmentSnapshot::sharesLocationWithCustomers)) {
            return emptyList()
        }

        val activeConsentedAssignments =
            VehicleAssignmentsTable
                .select(VehicleAssignmentsTable.id)
                .where {
                    VehicleAssignmentsTable.endedAt.isNull() and
                        VehicleAssignmentsTable.locationSharingConsentedAt.isNotNull()
                }
        return VehicleLocationHistoryOutboxTable
            .select(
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
            ).where {
                (VehicleLocationHistoryOutboxTable.assignmentId inSubQuery activeConsentedAssignments) and
                    (VehicleLocationHistoryOutboxTable.recordedAt greaterEq cutoff) and
                    (VehicleLocationHistoryOutboxTable.receivedAt greaterEq cutoff) and
                    (VehicleLocationHistoryOutboxTable.receivedAt lessEq asOf)
            }.withDistinctOn(VehicleLocationHistoryOutboxTable.assignmentId)
            .orderBy(
                VehicleLocationHistoryOutboxTable.assignmentId to SortOrder.ASC,
                VehicleLocationHistoryOutboxTable.recordedAt to SortOrder.DESC,
                VehicleLocationHistoryOutboxTable.locationSequence to SortOrder.DESC,
                VehicleLocationHistoryOutboxTable.id to SortOrder.DESC,
            ).map { row -> row.toOutboxLiveLocationUpdate(activeAssignmentsById) }
            .filter { update ->
                update.recordedAt >= activeAssignmentsById.getValue(checkNotNull(update.assignmentId)).startedAt
            }
    }

    private fun mergeLatestLocations(
        persistedLocations: List<VehicleLocationUpdate>,
        stagedLocations: List<VehicleLocationUpdate>,
    ): List<VehicleLocationUpdate> =
        (persistedLocations + stagedLocations)
            .groupBy { checkNotNull(it.assignmentId) }
            .values
            .map { assignmentLocations ->
                assignmentLocations.maxWith(
                    compareBy<VehicleLocationUpdate> { it.recordedAt }.thenBy { it.locationSequence },
                )
            }.sortedBy(VehicleLocationUpdate::vehicleId)

    override suspend fun findExistingIdempotencyKeys(keys: Set<UUID>): Set<UUID> {
        if (keys.isEmpty()) return emptySet()
        val keyStrings = keys.map(UUID::toString)
        val cutoff = PostgresDatabaseClock.now().minus(IDEMPOTENCY_KEY_PRUNING_WINDOW)
        return VehicleLocationsTable
            .select(VehicleLocationsTable.idempotencyKey)
            .where {
                (VehicleLocationsTable.receivedAt greaterEq cutoff) and
                    (VehicleLocationsTable.idempotencyKey inList keyStrings)
            }.mapTo(HashSet()) { row -> UUID.fromString(row[VehicleLocationsTable.idempotencyKey]) }
    }

    override suspend fun findLatestForAssignment(assignmentId: Long): VehicleLocationUpdate? {
        val cutoff = PostgresDatabaseClock.now().minus(IDEMPOTENCY_KEY_PRUNING_WINDOW)
        return VehicleLocationsTable
            .select(
                VehicleLocationsTable.vehicleId,
                VehicleLocationsTable.vendorUserId,
                VehicleLocationsTable.assignmentId,
                VehicleLocationsTable.latitude,
                VehicleLocationsTable.longitude,
                VehicleLocationsTable.recordedAt,
                VehicleLocationsTable.receivedAt,
                VehicleLocationsTable.locationSequence,
                VehicleLocationsTable.cellId,
                VehicleLocationsTable.idempotencyKey,
            ).where {
                (VehicleLocationsTable.receivedAt greaterEq cutoff) and
                    (VehicleLocationsTable.assignmentId eq assignmentId)
            }.orderBy(
                VehicleLocationsTable.recordedAt to SortOrder.DESC,
                VehicleLocationsTable.locationSequence to SortOrder.DESC,
                VehicleLocationsTable.id to SortOrder.DESC,
            ).limit(1)
            .singleOrNull()
            ?.let { row ->
                val vendorUserId = row[VehicleLocationsTable.vendorUserId] ?: return@let null
                VehicleLocationUpdate(
                    vehicleId = row[VehicleLocationsTable.vehicleId],
                    vendorUserId = vendorUserId,
                    latitude = row[VehicleLocationsTable.latitude].toDouble(),
                    longitude = row[VehicleLocationsTable.longitude].toDouble(),
                    recordedAt = row[VehicleLocationsTable.recordedAt],
                    cellId = CellId(row[VehicleLocationsTable.cellId]),
                    sharesLocationWithCustomers = false,
                    assignmentId = assignmentId,
                    idempotencyKey = UUID.fromString(row[VehicleLocationsTable.idempotencyKey]),
                    locationSequence = row[VehicleLocationsTable.locationSequence],
                    receivedAt = row[VehicleLocationsTable.receivedAt],
                )
            }
    }

    private fun ResultRow.toLiveLocationUpdate(
        activeAssignmentsById: Map<Long, ActiveVehicleLocationAssignmentSnapshot>,
    ): VehicleLocationUpdate {
        val assignmentId =
            checkNotNull(this[VehicleLocationsTable.assignmentId]) {
                "A consented assignment location must have an assignment id"
            }
        val assignment =
            checkNotNull(activeAssignmentsById[assignmentId]) {
                "A live-location snapshot row must belong to a current assignment"
            }
        val vendorUserId = checkNotNull(this[VehicleLocationsTable.vendorUserId])
        check(
            this[VehicleLocationsTable.vehicleId] == assignment.vehicleId &&
                vendorUserId == assignment.vendorUserId,
        ) {
            "A live-location snapshot row must match its current assignment"
        }

        return VehicleLocationUpdate(
            vehicleId = assignment.vehicleId,
            vendorUserId = assignment.vendorUserId,
            latitude = this[VehicleLocationsTable.latitude].toDouble(),
            longitude = this[VehicleLocationsTable.longitude].toDouble(),
            recordedAt = this[VehicleLocationsTable.recordedAt],
            cellId = CellId(this[VehicleLocationsTable.cellId]),
            sharesLocationWithCustomers = true,
            assignmentId = assignment.assignmentId,
            idempotencyKey = UUID.fromString(this[VehicleLocationsTable.idempotencyKey]),
            locationSequence = this[VehicleLocationsTable.locationSequence],
            receivedAt = this[VehicleLocationsTable.receivedAt],
        )
    }

    private fun ResultRow.toOutboxLiveLocationUpdate(
        activeAssignmentsById: Map<Long, ActiveVehicleLocationAssignmentSnapshot>,
    ): VehicleLocationUpdate {
        val assignmentId = this[VehicleLocationHistoryOutboxTable.assignmentId]
        val assignment =
            checkNotNull(activeAssignmentsById[assignmentId]) {
                "A live-location outbox row must belong to a current assignment"
            }
        val vendorUserId = this[VehicleLocationHistoryOutboxTable.vendorUserId]
        check(
            this[VehicleLocationHistoryOutboxTable.vehicleId] == assignment.vehicleId &&
                vendorUserId == assignment.vendorUserId,
        ) {
            "A live-location outbox row must match its current assignment"
        }

        return VehicleLocationUpdate(
            vehicleId = assignment.vehicleId,
            vendorUserId = assignment.vendorUserId,
            latitude = this[VehicleLocationHistoryOutboxTable.latitude].toDouble(),
            longitude = this[VehicleLocationHistoryOutboxTable.longitude].toDouble(),
            recordedAt = this[VehicleLocationHistoryOutboxTable.recordedAt],
            cellId = CellId(this[VehicleLocationHistoryOutboxTable.cellId]),
            sharesLocationWithCustomers = true,
            assignmentId = assignment.assignmentId,
            idempotencyKey = UUID.fromString(this[VehicleLocationHistoryOutboxTable.idempotencyKey]),
            locationSequence = this[VehicleLocationHistoryOutboxTable.locationSequence],
            receivedAt = this[VehicleLocationHistoryOutboxTable.receivedAt],
        )
    }

    override suspend fun insertAll(updates: List<VehicleLocationUpdate>) {
        if (updates.isEmpty()) return

        insertRows(updates)
    }

    override suspend fun insertAllForCurrentReferences(updates: List<VehicleLocationUpdate>): Int {
        if (updates.isEmpty()) return 0

        val assignmentsById = loadAssignmentReferences(updates)

        val (existingVehicleIds, existingVendorUserIds) = existingUnassignedReferenceIds(updates)

        val currentUpdates =
            updates.filter { update ->
                update.hasPersistableFields() &&
                    if (update.assignmentId == null) {
                        update.vehicleId in existingVehicleIds && update.vendorUserId in existingVendorUserIds
                    } else {
                        assignmentsById[update.assignmentId]?.let { assignment ->
                            assignment.vehicleId == update.vehicleId &&
                                assignment.vendorUserId == update.vendorUserId &&
                                !update.recordedAt.isBefore(assignment.startedAt) &&
                                (assignment.endedAt == null || !update.recordedAt.isAfter(assignment.endedAt))
                        } == true
                    }
            }

        insertRows(currentUpdates)
        return updates.size - currentUpdates.size
    }

    private fun existingUnassignedReferenceIds(updates: List<VehicleLocationUpdate>): Pair<Set<Long>, Set<Long>> {
        val unassignedUpdates = updates.filter { it.assignmentId == null }
        val vehicleIds = unassignedUpdates.map(VehicleLocationUpdate::vehicleId).toSet()
        val existingVehicleIds =
            if (vehicleIds.isEmpty()) {
                emptySet()
            } else {
                VehiclesTable
                    .select(VehiclesTable.id)
                    .where { VehiclesTable.id inList vehicleIds }
                    .map { it[VehiclesTable.id].value }
                    .toSet()
            }
        val vendorUserIds = unassignedUpdates.map(VehicleLocationUpdate::vendorUserId).toSet()
        val existingVendorUserIds =
            if (vendorUserIds.isEmpty()) {
                emptySet()
            } else {
                UsersTable
                    .select(UsersTable.id)
                    .where { UsersTable.id inList vendorUserIds }
                    .orderBy(UsersTable.id to SortOrder.ASC)
                    .forUpdate(ForUpdateOption.PostgreSQL.ForKeyShare())
                    .map { it[UsersTable.id].value }
                    .toSet()
            }
        return existingVehicleIds to existingVendorUserIds
    }

    private fun loadAssignmentReferences(updates: List<VehicleLocationUpdate>): Map<Long, AssignmentReference> {
        val assignmentIds = updates.mapNotNull(VehicleLocationUpdate::assignmentId).toSet()
        if (assignmentIds.isEmpty()) return emptyMap()
        return VehicleAssignmentsTable
            .select(
                VehicleAssignmentsTable.id,
                VehicleAssignmentsTable.vehicleId,
                VehicleAssignmentsTable.vendorUserId,
                VehicleAssignmentsTable.startedAt,
                VehicleAssignmentsTable.endedAt,
            ).where { VehicleAssignmentsTable.id inList assignmentIds }
            .associate { row ->
                row[VehicleAssignmentsTable.id].value to
                    AssignmentReference(
                        vehicleId = row[VehicleAssignmentsTable.vehicleId],
                        vendorUserId = row[VehicleAssignmentsTable.vendorUserId],
                        startedAt = row[VehicleAssignmentsTable.startedAt],
                        endedAt = row[VehicleAssignmentsTable.endedAt],
                    )
            }
    }

    private fun insertRows(updates: List<VehicleLocationUpdate>) {
        if (updates.isEmpty()) return

        updates.asSequence().chunked(MAX_HISTORY_ROWS_PER_INSERT).forEach { batch ->
            VehicleLocationsTable.batchInsert(
                data = batch,
                ignore = true,
                shouldReturnGeneratedValues = false,
                useMultiRowValues = true,
            ) { update ->
                this[VehicleLocationsTable.vehicleId] = update.vehicleId
                this[VehicleLocationsTable.vendorUserId] = update.vendorUserId
                this[VehicleLocationsTable.assignmentId] = update.assignmentId
                this[VehicleLocationsTable.latitude] = BigDecimal.valueOf(update.latitude)
                this[VehicleLocationsTable.longitude] = BigDecimal.valueOf(update.longitude)
                this[VehicleLocationsTable.recordedAt] = update.recordedAt
                this[VehicleLocationsTable.receivedAt] = update.receivedAt
                this[VehicleLocationsTable.locationSequence] = update.locationSequence
                this[VehicleLocationsTable.cellId] = update.cellId.value
                this[VehicleLocationsTable.idempotencyKey] = update.idempotencyKey.toString()
            }
        }
    }

    private fun VehicleLocationUpdate.hasPersistableFields(): Boolean =
        latitude.isFinite() &&
            longitude.isFinite() &&
            latitude in GeoBounds.MIN_LATITUDE..GeoBounds.MAX_LATITUDE &&
            longitude in GeoBounds.MIN_LONGITUDE..GeoBounds.MAX_LONGITUDE &&
            recordedAt in MIN_PERSISTABLE_TIMESTAMP..MAX_PERSISTABLE_TIMESTAMP &&
            receivedAt in MIN_PERSISTABLE_TIMESTAMP..MAX_PERSISTABLE_TIMESTAMP &&
            locationSequence >= 0 &&
            cellId.value.length <= H3CellIndexer.CELL_ADDRESS_MAX_LENGTH

    override suspend fun purgeOlderThanBatch(
        cutoff: Instant,
        limit: Int,
    ): Int = purgeVehicleLocationsOlderThanBatch(cutoff = cutoff, limit = limit)

    override suspend fun purgeOlderThan(cutoff: Instant): Int =
        drainChunkedDeletes(DEFAULT_PURGE_BATCH_SIZE) {
            purgeOlderThanBatch(cutoff = cutoff, limit = DEFAULT_PURGE_BATCH_SIZE)
        }

    override suspend fun eraseNextQueuedUserLocationsBatch(batchLimit: Int): Int? =
        eraseNextQueuedUserLocationsBatchInTx(batchLimit)
}

@Suppress("CommandInjection")
private fun purgeVehicleLocationsOlderThanBatch(
    cutoff: Instant,
    limit: Int,
): Int {
    require(limit > 0) { "Vehicle location purge limit must be positive, got $limit" }
    val sql =
        """
        WITH stale_assignments AS (
            SELECT id
            FROM vehicle_assignments
            WHERE ended_at IS NOT NULL
              AND ended_at < ?
        ),
        target AS (
            SELECT id, received_at
            FROM vehicle_locations
            WHERE assignment_id IN (SELECT id FROM stale_assignments)
               OR (assignment_id IS NULL AND recorded_at < ?)
            LIMIT ?
        ),
        deleted AS (
            DELETE FROM vehicle_locations AS vl
            USING target
            WHERE vl.id = target.id
              AND vl.received_at = target.received_at
            RETURNING 1
        )
        SELECT count(*) FROM deleted
        """.trimIndent()
    return checkNotNull(
        TransactionManager.current().exec(
            stmt = sql,
            args =
                listOf(
                    InstantTimestamptzColumnType() to cutoff,
                    InstantTimestamptzColumnType() to cutoff,
                    IntegerColumnType() to limit,
                ),
            explicitStatementType = StatementType.SELECT,
        ) { rs ->
            if (rs.next()) rs.getInt(1) else 0
        },
    )
}

@Suppress("CommandInjection")
private fun eraseNextQueuedUserLocationsBatchInTx(batchLimit: Int): Int? {
    require(batchLimit > 0) { "User location erasure batch limit must be positive, got $batchLimit" }
    val queuedUserId = claimNextQueuedErasureUserId() ?: return null
    val deleteBatchSql =
        """
        WITH target AS (
            SELECT id, received_at
            FROM vehicle_locations
            WHERE vendor_user_id = ?
            LIMIT ?
        ),
        deleted AS (
            DELETE FROM vehicle_locations AS vl
            USING target
            WHERE vl.id = target.id
              AND vl.received_at = target.received_at
            RETURNING 1
        )
        SELECT count(*) FROM deleted
        """.trimIndent()
    val deletedCount =
        checkNotNull(
            TransactionManager.current().exec(
                stmt = deleteBatchSql,
                args =
                    listOf(
                        LongColumnType() to queuedUserId,
                        IntegerColumnType() to batchLimit,
                    ),
                explicitStatementType = StatementType.SELECT,
            ) { rs ->
                if (rs.next()) rs.getInt(1) else 0
            },
        )
    if (deletedCount < batchLimit && !hasRemainingLocationsForVendor(queuedUserId)) {
        UserLocationErasureQueueTable.deleteWhere { UserLocationErasureQueueTable.userId eq queuedUserId }
    }
    return deletedCount
}

private fun claimNextQueuedErasureUserId(): Long? =
    UserLocationErasureQueueTable
        .select(UserLocationErasureQueueTable.userId)
        .orderBy(
            UserLocationErasureQueueTable.requestedAt to SortOrder.ASC,
            UserLocationErasureQueueTable.userId to SortOrder.ASC,
        ).limit(1)
        .forUpdate(
            ForUpdateOption.PostgreSQL.ForUpdate(
                mode = ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED,
                UserLocationErasureQueueTable,
            ),
        ).singleOrNull()
        ?.get(UserLocationErasureQueueTable.userId)

private fun hasRemainingLocationsForVendor(vendorUserId: Long): Boolean =
    VehicleLocationsTable
        .select(VehicleLocationsTable.id)
        .where { VehicleLocationsTable.vendorUserId eq vendorUserId }
        .limit(1)
        .singleOrNull() != null
