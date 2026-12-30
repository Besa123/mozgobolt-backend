/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehiclePing.data.repository

import com.mozgobolt.core.database.ChunkedCtidPurgeTable
import com.mozgobolt.core.database.DEFAULT_PURGE_BATCH_SIZE
import com.mozgobolt.core.database.InstantTimestamptzColumnType
import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.core.database.deleteChunkedBatchByCtid
import com.mozgobolt.core.database.drainChunkedDeletes
import com.mozgobolt.feature.vehiclePing.data.database.VehiclePingsTable
import com.mozgobolt.feature.vehiclePing.data.mapper.toVehiclePing
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingRepository
import com.mozgobolt.feature.vehiclePing.domain.model.VehiclePing
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.upsertReturning
import java.time.Instant

class VehiclePingRepositoryI : VehiclePingRepository {
    override suspend fun currentDatabaseTime(): Instant = PostgresDatabaseClock.now()

    override suspend fun lastSentAt(
        vehicleId: Long,
        buyerUserId: Long,
    ): Instant? {
        val sentAt = VehiclePingsTable.sentAt
        return VehiclePingsTable
            .select(sentAt)
            .where {
                (VehiclePingsTable.vehicleId eq vehicleId) and (VehiclePingsTable.buyerUserId eq buyerUserId)
            }.singleOrNull()
            ?.get(sentAt)
    }

    override suspend fun countRecentPingsForVehicle(
        vehicleId: Long,
        since: Instant,
    ): Long =
        VehiclePingsTable
            .select(VehiclePingsTable.buyerUserId)
            .where {
                (VehiclePingsTable.vehicleId eq vehicleId) and (VehiclePingsTable.sentAt greater since)
            }.count()

    override suspend fun recordLatest(
        vehicleId: Long,
        buyerUserId: Long,
        sentAt: Instant,
    ): VehiclePing =
        VehiclePingsTable
            .upsertReturning(
                VehiclePingsTable.vehicleId,
                VehiclePingsTable.buyerUserId,
                returning = VEHICLE_PING_COLUMNS,
                onUpdate = { update ->
                    update[VehiclePingsTable.sentAt] = insertValue(VehiclePingsTable.sentAt)
                },
            ) {
                it[VehiclePingsTable.vehicleId] = vehicleId
                it[VehiclePingsTable.buyerUserId] = buyerUserId
                it[VehiclePingsTable.sentAt] = sentAt
            }.single()
            .toVehiclePing()

    override suspend fun purgeOlderThanBatch(
        cutoff: Instant,
        limit: Int,
    ): Int =
        purgeOlderThanBatch(
            cutoff = cutoff,
            limit = limit,
            excludeUserIds = emptySet(),
            excludeVehicleIds = emptySet(),
            excludeCompanyIds = emptySet(),
        )

    override suspend fun purgeOlderThanBatch(
        cutoff: Instant,
        limit: Int,
        excludeUserIds: Set<Long>,
        excludeVehicleIds: Set<Long>,
        excludeCompanyIds: Set<Long>,
    ): Int {
        val predicates = mutableListOf("sent_at < ?")
        val args = mutableListOf<Pair<IColumnType<*>, Any?>>(InstantTimestamptzColumnType() to cutoff)
        if (excludeUserIds.isNotEmpty()) {
            predicates += "NOT (buyer_user_id = ANY(?::bigint[]))"
            args += ArrayColumnType<Long, List<Long>>(LongColumnType()) to excludeUserIds.toList()
        }
        if (excludeVehicleIds.isNotEmpty()) {
            predicates += "NOT (vehicle_id = ANY(?::bigint[]))"
            args += ArrayColumnType<Long, List<Long>>(LongColumnType()) to excludeVehicleIds.toList()
        }
        if (excludeCompanyIds.isNotEmpty()) {
            predicates +=
                "NOT EXISTS (SELECT 1 FROM vehicles v WHERE v.id = vehicle_pings.vehicle_id " +
                "AND v.company_id = ANY(?::bigint[]))"
            args += ArrayColumnType<Long, List<Long>>(LongColumnType()) to excludeCompanyIds.toList()
        }
        return deleteChunkedBatchByCtid(
            table = ChunkedCtidPurgeTable.VEHICLE_PINGS,
            wherePredicateSql = predicates.joinToString(" AND "),
            args = args,
            batchLimit = limit,
        )
    }

    override suspend fun purgeOlderThan(cutoff: Instant): Int =
        drainChunkedDeletes(DEFAULT_PURGE_BATCH_SIZE) {
            purgeOlderThanBatch(cutoff = cutoff, limit = DEFAULT_PURGE_BATCH_SIZE)
        }

    private companion object {
        private val VEHICLE_PING_COLUMNS =
            listOf(
                VehiclePingsTable.vehicleId,
                VehiclePingsTable.buyerUserId,
                VehiclePingsTable.sentAt,
            )
    }
}
