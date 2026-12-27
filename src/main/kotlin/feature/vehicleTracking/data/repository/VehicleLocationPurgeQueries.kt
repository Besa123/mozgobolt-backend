/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.repository

import com.mozgobolt.core.database.InstantTimestamptzColumnType
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleTracking.data.database.UserLocationErasureQueueTable
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationsTable
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.notInSubQuery
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.time.Instant

@Suppress("CommandInjection")
internal fun purgeVehicleLocationsOlderThanBatch(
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
            ORDER BY received_at ASC, id ASC
            LIMIT ?
            FOR UPDATE SKIP LOCKED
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

internal fun purgeVehicleLocationsOlderThanBatchExcluding(
    cutoff: Instant,
    limit: Int,
    excludeUserIds: Set<Long>,
    excludeVehicleIds: Set<Long> = emptySet(),
    excludeCompanyIds: Set<Long> = emptySet(),
): Int {
    require(limit > 0) { "Vehicle location purge limit must be positive, got $limit" }
    val staleAssignments =
        VehicleAssignmentsTable
            .select(VehicleAssignmentsTable.id)
            .where {
                VehicleAssignmentsTable.endedAt.isNotNull() and
                    (VehicleAssignmentsTable.endedAt less cutoff)
            }
    var condition: Op<Boolean> =
        (VehicleLocationsTable.assignmentId inSubQuery staleAssignments) or
            (VehicleLocationsTable.assignmentId.isNull() and (VehicleLocationsTable.recordedAt less cutoff))
    if (excludeUserIds.isNotEmpty()) {
        condition =
            condition and
            (
                VehicleLocationsTable.vendorUserId.isNull() or
                    (VehicleLocationsTable.vendorUserId notInList excludeUserIds)
            )
    }
    if (excludeVehicleIds.isNotEmpty()) {
        condition = condition and (VehicleLocationsTable.vehicleId notInList excludeVehicleIds)
    }
    if (excludeCompanyIds.isNotEmpty()) {
        val heldCompanyVehicles =
            VehiclesTable
                .select(VehiclesTable.id)
                .where { VehiclesTable.companyId inList excludeCompanyIds }
        condition = condition and (VehicleLocationsTable.vehicleId notInSubQuery heldCompanyVehicles)
    }
    val targets =
        VehicleLocationsTable
            .select(VehicleLocationsTable.id, VehicleLocationsTable.receivedAt)
            .where { condition }
            .orderBy(
                VehicleLocationsTable.receivedAt to SortOrder.ASC,
                VehicleLocationsTable.id to SortOrder.ASC,
            ).limit(limit)
            .map { row -> row[VehicleLocationsTable.id].value to row[VehicleLocationsTable.receivedAt] }
    return deleteVehicleLocationTargets(targets)
}

internal fun deleteVehicleLocationsByAssignmentBatch(
    assignmentId: Long,
    limit: Int,
): Int {
    require(limit > 0) { "Batch limit must be positive, got $limit" }
    val targets =
        VehicleLocationsTable
            .select(VehicleLocationsTable.id, VehicleLocationsTable.receivedAt)
            .where { VehicleLocationsTable.assignmentId eq assignmentId }
            .orderBy(
                VehicleLocationsTable.receivedAt to SortOrder.ASC,
                VehicleLocationsTable.id to SortOrder.ASC,
            ).limit(limit)
            .map { row -> row[VehicleLocationsTable.id].value to row[VehicleLocationsTable.receivedAt] }
    return deleteVehicleLocationTargets(targets)
}

private fun deleteVehicleLocationTargets(targets: List<Pair<Long, Instant>>): Int {
    if (targets.isEmpty()) return 0
    val targetIds = targets.map { pair -> pair.first }
    val minReceivedAt = targets.minOf { pair -> pair.second }
    val maxReceivedAt = targets.maxOf { pair -> pair.second }
    return VehicleLocationsTable.deleteWhere {
        (VehicleLocationsTable.id inList targetIds) and
            (VehicleLocationsTable.receivedAt greaterEq minReceivedAt) and
            (VehicleLocationsTable.receivedAt lessEq maxReceivedAt)
    }
}

@Suppress("CommandInjection")
internal fun eraseNextQueuedUserLocationsBatchInTx(
    batchLimit: Int,
    excludeUserIds: Set<Long>,
): Int? {
    require(batchLimit > 0) { "User location erasure batch limit must be positive, got $batchLimit" }
    val queuedUserId = claimNextQueuedErasureUserId(excludeUserIds) ?: return null
    val deleteBatchSql =
        """
        WITH target AS (
            SELECT id, received_at
            FROM vehicle_locations
            WHERE vendor_user_id = ?
            ORDER BY received_at ASC, id ASC
            LIMIT ?
            FOR UPDATE SKIP LOCKED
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

private fun claimNextQueuedErasureUserId(excludeUserIds: Set<Long>): Long? {
    val query = UserLocationErasureQueueTable.select(UserLocationErasureQueueTable.userId)
    if (excludeUserIds.isNotEmpty()) {
        query.where { UserLocationErasureQueueTable.userId notInList excludeUserIds }
    }
    return query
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
}

private fun hasRemainingLocationsForVendor(vendorUserId: Long): Boolean =
    !VehicleLocationsTable
        .select(VehicleLocationsTable.id)
        .where { VehicleLocationsTable.vendorUserId eq vendorUserId }
        .limit(1)
        .empty()
