/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.data.repository

import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentPauseIntervalsTable
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleAssignment.data.mapper.toVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.data.mapper.toVehicleAssignmentPauseInterval
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.TelemetrySequenceReservation
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentPauseInterval
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.updateReturning
import java.time.Instant
import java.time.OffsetDateTime

class VehicleAssignmentRepositoryI : VehicleAssignmentRepository {
    override suspend fun currentDatabaseTime(): Instant = PostgresDatabaseClock.now()

    override suspend fun findById(assignmentId: Long): VehicleAssignment? =
        VehicleAssignmentsTable
            .select(ASSIGNMENT_COLUMNS)
            .where { VehicleAssignmentsTable.id eq assignmentId }
            .singleOrNull()
            ?.toVehicleAssignment()

    override suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment? =
        VehicleAssignmentsTable
            .select(ASSIGNMENT_COLUMNS)
            .where {
                (VehicleAssignmentsTable.vendorUserId eq vendorUserId) and
                    VehicleAssignmentsTable.endedAt.isNull()
            }.singleOrNull()
            ?.toVehicleAssignment()

    override suspend fun findActiveDetailsForVendor(vendorUserId: Long): ActiveVehicleAssignment? =
        (VehicleAssignmentsTable innerJoin VehiclesTable)
            .select(
                VehicleAssignmentsTable.id,
                VehicleAssignmentsTable.vehicleId,
                VehiclesTable.companyId,
                VehiclesTable.label,
                VehiclesTable.licensePlate,
                VehicleAssignmentsTable.locationSharingConsentedAt,
                VehicleAssignmentsTable.trackingPaused,
                VehicleAssignmentsTable.trackingPausedAt,
            ).where {
                (VehicleAssignmentsTable.vendorUserId eq vendorUserId) and
                    VehicleAssignmentsTable.endedAt.isNull()
            }.limit(1)
            .map { row ->
                ActiveVehicleAssignment(
                    id = row[VehicleAssignmentsTable.id].value,
                    vehicleId = row[VehicleAssignmentsTable.vehicleId],
                    companyId = row[VehiclesTable.companyId],
                    vehicleLabel = row[VehiclesTable.label],
                    licensePlate = row[VehiclesTable.licensePlate],
                    sharesLocationWithCustomers =
                        row[VehicleAssignmentsTable.locationSharingConsentedAt] != null,
                    trackingPaused = row[VehicleAssignmentsTable.trackingPaused],
                    trackingPausedAt = row[VehicleAssignmentsTable.trackingPausedAt],
                )
            }.firstOrNull()

    override suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment? =
        VehicleAssignmentsTable
            .select(ASSIGNMENT_COLUMNS)
            .where {
                (VehicleAssignmentsTable.vehicleId eq vehicleId) and
                    VehicleAssignmentsTable.endedAt.isNull()
            }.singleOrNull()
            ?.toVehicleAssignment()

    override suspend fun findActiveForVehicles(vehicleIds: Collection<Long>): Map<Long, VehicleAssignment> {
        val distinctIds = vehicleIds.distinct()
        if (distinctIds.isEmpty()) return emptyMap()

        return VehicleAssignmentsTable
            .select(ASSIGNMENT_COLUMNS)
            .where {
                (VehicleAssignmentsTable.vehicleId inList distinctIds) and
                    VehicleAssignmentsTable.endedAt.isNull()
            }.map { it.toVehicleAssignment() }
            .associateBy(VehicleAssignment::vehicleId)
    }

    override suspend fun findAllForCompany(companyId: Long): List<VehicleAssignment> =
        (VehicleAssignmentsTable innerJoin VehiclesTable)
            .select(ASSIGNMENT_COLUMNS)
            .where { VehiclesTable.companyId eq companyId }
            .orderBy(VehicleAssignmentsTable.id to SortOrder.ASC)
            .map { it.toVehicleAssignment() }

    override suspend fun findAllForVendor(vendorUserId: Long): List<VehicleAssignment> =
        VehicleAssignmentsTable
            .select(ASSIGNMENT_COLUMNS)
            .where { VehicleAssignmentsTable.vendorUserId eq vendorUserId }
            .orderBy(VehicleAssignmentsTable.id to SortOrder.ASC)
            .map { it.toVehicleAssignment() }

    override suspend fun findActiveForCompany(companyId: Long): List<VehicleAssignment> =
        (VehicleAssignmentsTable innerJoin VehiclesTable)
            .select(ASSIGNMENT_COLUMNS)
            .where {
                (VehiclesTable.companyId eq companyId) and
                    VehicleAssignmentsTable.endedAt.isNull()
            }.orderBy(VehicleAssignmentsTable.id to SortOrder.ASC)
            .map { it.toVehicleAssignment() }

    override suspend fun findStaleActiveBefore(
        cutoff: Instant,
        limit: Int,
    ): List<VehicleAssignment> =
        VehicleAssignmentsTable
            .select(ASSIGNMENT_COLUMNS)
            .where {
                VehicleAssignmentsTable.endedAt.isNull() and
                    (
                        (
                            VehicleAssignmentsTable.lastTelemetryAt.isNull() and
                                (VehicleAssignmentsTable.startedAt less cutoff)
                        ) or
                            (VehicleAssignmentsTable.lastTelemetryAt less cutoff)
                    )
            }.orderBy(VehicleAssignmentsTable.id to SortOrder.ASC)
            .limit(limit)
            .forUpdate(
                ForUpdateOption.PostgreSQL.ForNoKeyUpdate(
                    mode = ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED,
                    VehicleAssignmentsTable,
                ),
            ).map { it.toVehicleAssignment() }

    // insertIgnore (Postgres `ON CONFLICT DO NOTHING`, no target needed since both partial
    // unique indexes should be treated the same way) rather than catching a constraint-violation
    // exception: a unique violation aborts the *entire* Postgres transaction, not just this
    // statement, so anything caught here would still need a SAVEPOINT to keep the transaction
    // usable afterward. insertIgnore never raises the error in the first place — same proven
    // pattern this codebase already used for exactly this kind of race (see git history).
    override suspend fun startAssignment(
        vehicleId: Long,
        vendorUserId: Long,
        startedAt: Instant,
    ): VehicleAssignment? =
        startAssignment(
            vehicleId = vehicleId,
            vendorUserId = vendorUserId,
            startedAt = startedAt,
            locationSharingConsentedAt = null,
            sessionFamilyId = null,
        )

    override suspend fun startAssignment(
        vehicleId: Long,
        vendorUserId: Long,
        startedAt: Instant,
        locationSharingConsentedAt: Instant?,
    ): VehicleAssignment? =
        startAssignment(
            vehicleId = vehicleId,
            vendorUserId = vendorUserId,
            startedAt = startedAt,
            locationSharingConsentedAt = locationSharingConsentedAt,
            sessionFamilyId = null,
        )

    override suspend fun startAssignment(
        vehicleId: Long,
        vendorUserId: Long,
        startedAt: Instant,
        locationSharingConsentedAt: Instant?,
        sessionFamilyId: String?,
        actorCapacity: DriverActorCapacity,
        isDriverContactSharingEnabled: Boolean,
    ): VehicleAssignment? {
        val insertedCount =
            VehicleAssignmentsTable
                .insertIgnore {
                    it[VehicleAssignmentsTable.vehicleId] = vehicleId
                    it[VehicleAssignmentsTable.vendorUserId] = vendorUserId
                    it[VehicleAssignmentsTable.startedAt] = startedAt
                    it[VehicleAssignmentsTable.sessionFamilyId] = sessionFamilyId
                    it[VehicleAssignmentsTable.locationSharingConsentedAt] = locationSharingConsentedAt
                    it[VehicleAssignmentsTable.actorCapacity] = actorCapacity
                    it[VehicleAssignmentsTable.driverContactSharingEnabled] = isDriverContactSharingEnabled
                }.insertedCount

        return insertedCount.takeIf { it > 0 }?.let {
            VehicleAssignmentsTable
                .select(ASSIGNMENT_COLUMNS)
                .where {
                    (VehicleAssignmentsTable.vehicleId eq vehicleId) and
                        (VehicleAssignmentsTable.vendorUserId eq vendorUserId) and
                        VehicleAssignmentsTable.endedAt.isNull()
                }.singleOrNull()
                ?.toVehicleAssignment()
        }
    }

    override suspend fun pauseActiveAssignment(
        assignmentId: Long,
        companyId: Long,
        pausedAt: Instant,
    ): VehicleAssignment? {
        val updated =
            VehicleAssignmentsTable
                .updateReturning(
                    returning = ASSIGNMENT_COLUMNS,
                    where = {
                        (VehicleAssignmentsTable.id eq assignmentId) and
                            VehicleAssignmentsTable.endedAt.isNull() and
                            (VehicleAssignmentsTable.trackingPaused eq false)
                    },
                ) {
                    it[VehicleAssignmentsTable.trackingPaused] = true
                    it[VehicleAssignmentsTable.trackingPausedAt] = pausedAt
                }.singleOrNull()
                ?.toVehicleAssignment()
                ?: return null

        VehicleAssignmentPauseIntervalsTable.insert {
            it[VehicleAssignmentPauseIntervalsTable.assignmentId] = assignmentId
            it[VehicleAssignmentPauseIntervalsTable.companyId] = companyId
            it[VehicleAssignmentPauseIntervalsTable.pausedAt] = pausedAt
            it[VehicleAssignmentPauseIntervalsTable.resumedAt] = null
        }
        return updated
    }

    override suspend fun resumeActiveAssignment(
        assignmentId: Long,
        resumedAt: Instant,
    ): VehicleAssignment? {
        val updated =
            VehicleAssignmentsTable
                .updateReturning(
                    returning = ASSIGNMENT_COLUMNS,
                    where = {
                        (VehicleAssignmentsTable.id eq assignmentId) and
                            VehicleAssignmentsTable.endedAt.isNull() and
                            (VehicleAssignmentsTable.trackingPaused eq true)
                    },
                ) {
                    it[VehicleAssignmentsTable.trackingPaused] = false
                    it[VehicleAssignmentsTable.trackingPausedAt] = null
                }.singleOrNull()
                ?.toVehicleAssignment()
                ?: return null

        VehicleAssignmentPauseIntervalsTable.update(
            where = {
                (VehicleAssignmentPauseIntervalsTable.assignmentId eq assignmentId) and
                    VehicleAssignmentPauseIntervalsTable.resumedAt.isNull()
            },
        ) {
            it[VehicleAssignmentPauseIntervalsTable.resumedAt] = resumedAt
        }
        return updated
    }

    override suspend fun findPauseIntervals(assignmentId: Long): List<VehicleAssignmentPauseInterval> =
        VehicleAssignmentPauseIntervalsTable
            .select(PAUSE_INTERVAL_COLUMNS)
            .where { VehicleAssignmentPauseIntervalsTable.assignmentId eq assignmentId }
            .orderBy(
                VehicleAssignmentPauseIntervalsTable.pausedAt to SortOrder.ASC,
                VehicleAssignmentPauseIntervalsTable.id to SortOrder.ASC,
            ).map { it.toVehicleAssignmentPauseInterval() }

    override suspend fun recordTelemetryReceived(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
        receivedAt: Instant,
    ): Boolean {
        val updated =
            VehicleAssignmentsTable.update(
                where = {
                    (VehicleAssignmentsTable.id eq assignmentId) and
                        (VehicleAssignmentsTable.vendorUserId eq vendorUserId) and
                        (
                            VehicleAssignmentsTable.sessionFamilyId.isNull() or
                                (VehicleAssignmentsTable.sessionFamilyId eq sessionFamilyId)
                        ) and
                        VehicleAssignmentsTable.endedAt.isNull()
                },
            ) {
                it[VehicleAssignmentsTable.lastTelemetryAt] = receivedAt
                it[VehicleAssignmentsTable.sessionFamilyId] = sessionFamilyId
                it[VehicleAssignmentsTable.lastLocationSequence] =
                    VehicleAssignmentsTable.lastLocationSequence + 1
            }
        return updated == 1
    }

    override suspend fun lockActiveAssignmentForTelemetry(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
    ): Boolean =
        VehicleAssignmentsTable
            .select(VehicleAssignmentsTable.id)
            .where {
                (VehicleAssignmentsTable.id eq assignmentId) and
                    (VehicleAssignmentsTable.vendorUserId eq vendorUserId) and
                    (
                        VehicleAssignmentsTable.sessionFamilyId.isNull() or
                            (VehicleAssignmentsTable.sessionFamilyId eq sessionFamilyId)
                    ) and
                    VehicleAssignmentsTable.endedAt.isNull()
            }.forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
            .singleOrNull() != null

    @Suppress("SqlInjection", "CommandInjection")
    override suspend fun reserveTelemetrySequences(
        assignmentId: Long,
        vendorUserId: Long,
        sessionFamilyId: String,
        pointCount: Int,
    ): TelemetrySequenceReservation? {
        require(pointCount > 0) { "Telemetry sequence reservation must contain at least one point" }
        return TransactionManager.current().exec(
            stmt =
                """
                    |UPDATE vehicle_assignments
                    |SET last_location_sequence = last_location_sequence + ?,
                    |    last_telemetry_at = clock_timestamp(),
                    |    session_family_id = ?
                    |WHERE id = ?
                    |  AND vendor_user_id = ?
                    |  AND (session_family_id IS NULL OR session_family_id = ?)
                    |  AND ended_at IS NULL
                    |RETURNING last_location_sequence, last_telemetry_at
                """.trimMargin(),
            args =
                listOf(
                    IntegerColumnType() to pointCount,
                    VarCharColumnType() to sessionFamilyId,
                    LongColumnType() to assignmentId,
                    LongColumnType() to vendorUserId,
                    VarCharColumnType() to sessionFamilyId,
                ),
            explicitStatementType = StatementType.SELECT,
        ) { resultSet ->
            if (!resultSet.next()) {
                null
            } else {
                val lastSequence = resultSet.getLong("last_location_sequence")
                val receivedAt =
                    requireNotNull(resultSet.getObject("last_telemetry_at", OffsetDateTime::class.java)).toInstant()
                TelemetrySequenceReservation(
                    firstSequence = lastSequence - pointCount + 1,
                    receivedAt = receivedAt,
                )
            }
        }
    }

    override suspend fun endAssignment(
        id: Long,
        endedAt: Instant,
    ): Boolean = endAssignment(id = id, endedAt = endedAt, shiftDurationSeconds = null)

    override suspend fun endAssignment(
        id: Long,
        endedAt: Instant,
        shiftDurationSeconds: Long?,
    ): Boolean {
        val updated =
            VehicleAssignmentsTable.update(
                where = {
                    (VehicleAssignmentsTable.id eq id) and
                        VehicleAssignmentsTable.endedAt.isNull()
                },
            ) {
                it[VehicleAssignmentsTable.endedAt] = endedAt
                it[VehicleAssignmentsTable.trackingPaused] = false
                it[VehicleAssignmentsTable.trackingPausedAt] = null
                if (shiftDurationSeconds != null) {
                    it[VehicleAssignmentsTable.shiftDurationSeconds] = shiftDurationSeconds
                }
            }
        if (updated == 1) {
            VehicleAssignmentPauseIntervalsTable.update(
                where = {
                    (VehicleAssignmentPauseIntervalsTable.assignmentId eq id) and
                        VehicleAssignmentPauseIntervalsTable.resumedAt.isNull()
                },
            ) {
                it[VehicleAssignmentPauseIntervalsTable.resumedAt] = endedAt
            }
        }
        return updated == 1
    }

    private companion object {
        private val ASSIGNMENT_COLUMNS =
            listOf(
                VehicleAssignmentsTable.id,
                VehicleAssignmentsTable.vehicleId,
                VehicleAssignmentsTable.vendorUserId,
                VehicleAssignmentsTable.startedAt,
                VehicleAssignmentsTable.sessionFamilyId,
                VehicleAssignmentsTable.endedAt,
                VehicleAssignmentsTable.locationSharingConsentedAt,
                VehicleAssignmentsTable.lastTelemetryAt,
                VehicleAssignmentsTable.trackingPaused,
                VehicleAssignmentsTable.trackingPausedAt,
                VehicleAssignmentsTable.actorCapacity,
                VehicleAssignmentsTable.driverContactSharingEnabled,
                VehicleAssignmentsTable.shiftDurationSeconds,
                VehicleAssignmentsTable.shiftDistanceMeters,
            )

        private val PAUSE_INTERVAL_COLUMNS =
            listOf(
                VehicleAssignmentPauseIntervalsTable.id,
                VehicleAssignmentPauseIntervalsTable.assignmentId,
                VehicleAssignmentPauseIntervalsTable.companyId,
                VehicleAssignmentPauseIntervalsTable.pausedAt,
                VehicleAssignmentPauseIntervalsTable.resumedAt,
            )
    }
}
