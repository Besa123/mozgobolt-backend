/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.data.repository

import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.pageResultFromOversized
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicle.data.mapper.toVehicle
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.model.UpdateVehiclePictureWithConsent
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.updateReturning
import java.time.Instant

private val VEHICLE_COLUMNS =
    listOf(
        VehiclesTable.id,
        VehiclesTable.companyId,
        VehiclesTable.label,
        VehiclesTable.licensePlate,
        VehiclesTable.pictureUrl,
        VehiclesTable.pictureStorageKey,
        VehiclesTable.createdAt,
        VehiclesTable.archivedAt,
        VehiclesTable.version,
        VehiclesTable.quarantinedAt,
        VehiclesTable.quarantineReasonCode,
        VehiclesTable.quarantineAuthorityRef,
        VehiclesTable.photoConsentAttestedAt,
        VehiclesTable.photoConsentAttestedByUserId,
    )

class VehicleRepositoryI : VehicleRepository {
    // insertIgnore (Postgres `ON CONFLICT DO NOTHING`), not a caught unique-constraint exception:
    // a violation aborts the *entire* Postgres transaction, so this must never raise the error in
    // the first place — same proven pattern as CompanyMembershipRepositoryI.addIfAbsent.
    override suspend fun create(
        companyId: Long,
        label: String,
        licensePlate: String,
        pictureUrl: String?,
    ): Vehicle? {
        val insertedCount =
            VehiclesTable
                .insertIgnore {
                    it[VehiclesTable.companyId] = companyId
                    it[VehiclesTable.label] = label
                    it[VehiclesTable.licensePlate] = licensePlate
                    it[VehiclesTable.pictureUrl] = pictureUrl
                    it[VehiclesTable.createdAt] = Instant.now()
                }.insertedCount

        return insertedCount.takeIf { it > 0 }?.let { findByCompanyAndPlate(companyId, licensePlate) }
    }

    override suspend fun findById(vehicleId: Long): Vehicle? =
        VehiclesTable
            .select(VEHICLE_COLUMNS)
            .where { VehiclesTable.id eq vehicleId }
            .singleOrNull()
            ?.toVehicle()

    override suspend fun findCompanyIdsByVehicleIds(vehicleIds: Set<Long>): Map<Long, Long> {
        if (vehicleIds.isEmpty()) return emptyMap()

        return VehiclesTable
            .select(VehiclesTable.id, VehiclesTable.companyId)
            .where { VehiclesTable.id inList vehicleIds }
            .associate { row -> row[VehiclesTable.id].value to row[VehiclesTable.companyId] }
    }

    override suspend fun findByIdForUpdate(vehicleId: Long): Vehicle? =
        VehiclesTable
            .select(VEHICLE_COLUMNS)
            .where { VehiclesTable.id eq vehicleId }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
            .singleOrNull()
            ?.toVehicle()

    override suspend fun findAllByCompany(companyId: Long): List<Vehicle> =
        VehiclesTable
            .select(VEHICLE_COLUMNS)
            .where { (VehiclesTable.companyId eq companyId) and VehiclesTable.archivedAt.isNull() }
            .orderBy(VehiclesTable.id to SortOrder.ASC)
            .map { it.toVehicle() }

    override suspend fun findPageByCompany(
        companyId: Long,
        limit: Int,
        cursor: IdKeysetCursor?,
    ): PageResult<Vehicle> {
        val query =
            VehiclesTable
                .select(VEHICLE_COLUMNS)
                .where { (VehiclesTable.companyId eq companyId) and VehiclesTable.archivedAt.isNull() }
        cursor?.let { seek ->
            query.andWhere { VehiclesTable.id greater seek.id }
        }
        val rows =
            query
                .orderBy(VehiclesTable.id to SortOrder.ASC)
                .limit(limit + 1)
                .map { it.toVehicle() }
        return pageResultFromOversized(rows, limit)
    }

    override suspend fun findAllIdsByCompany(companyId: Long): List<Long> =
        VehiclesTable
            .select(VehiclesTable.id)
            .where { VehiclesTable.companyId eq companyId }
            .orderBy(VehiclesTable.id to SortOrder.ASC)
            .map { it[VehiclesTable.id].value }

    override suspend fun findAllPictureStorageKeysByCompany(companyId: Long): List<String> =
        VehiclesTable
            .select(VehiclesTable.pictureStorageKey)
            .where { (VehiclesTable.companyId eq companyId) and VehiclesTable.pictureStorageKey.isNotNull() }
            .orderBy(VehiclesTable.id to SortOrder.ASC)
            .mapNotNull { it[VehiclesTable.pictureStorageKey] }

    override suspend fun findByCompanyAndPlate(
        companyId: Long,
        licensePlate: String,
    ): Vehicle? =
        VehiclesTable
            .select(VEHICLE_COLUMNS)
            .where { (VehiclesTable.companyId eq companyId) and (VehiclesTable.licensePlate eq licensePlate) }
            .singleOrNull()
            ?.toVehicle()

    override suspend fun updateDetails(
        vehicleId: Long,
        companyId: Long,
        licensePlate: String,
        pictureUrl: String?,
        pictureStorageKey: String?,
        expectedVersion: Long,
    ): Vehicle? =
        VehiclesTable
            .updateReturning(
                returning = VEHICLE_COLUMNS,
                where = {
                    (VehiclesTable.id eq vehicleId) and
                        (VehiclesTable.companyId eq companyId) and
                        VehiclesTable.archivedAt.isNull() and
                        (VehiclesTable.version eq expectedVersion)
                },
            ) {
                it[VehiclesTable.licensePlate] = licensePlate
                it[VehiclesTable.pictureUrl] = pictureUrl
                it[VehiclesTable.pictureStorageKey] = pictureStorageKey
                it[VehiclesTable.version] = expectedVersion + 1L
            }.singleOrNull()
            ?.toVehicle()

    override suspend fun archive(vehicleId: Long): Boolean {
        val updated =
            VehiclesTable.update(
                where = { (VehiclesTable.id eq vehicleId) and VehiclesTable.archivedAt.isNull() },
            ) {
                it[VehiclesTable.archivedAt] = Instant.now()
            }
        return updated > 0
    }

    override suspend fun updatePictureUrl(
        vehicleId: Long,
        pictureUrl: String?,
        pictureStorageKey: String?,
        expectedVersion: Long?,
    ): Vehicle? =
        VehiclesTable
            .updateReturning(
                returning = VEHICLE_COLUMNS,
                where = {
                    val byId = VehiclesTable.id eq vehicleId
                    if (expectedVersion != null) {
                        byId and (VehiclesTable.version eq expectedVersion)
                    } else {
                        byId
                    }
                },
            ) {
                it[VehiclesTable.pictureUrl] = pictureUrl
                it[VehiclesTable.pictureStorageKey] = pictureStorageKey
                it[VehiclesTable.version] = VehiclesTable.version + 1L
            }.singleOrNull()
            ?.toVehicle()

    override suspend fun updatePictureWithConsent(update: UpdateVehiclePictureWithConsent): Vehicle? =
        VehiclesTable
            .updateReturning(
                returning = VEHICLE_COLUMNS,
                where = {
                    val byId = VehiclesTable.id eq update.vehicleId
                    if (update.expectedVersion != null) {
                        byId and (VehiclesTable.version eq update.expectedVersion)
                    } else {
                        byId
                    }
                },
            ) {
                it[VehiclesTable.pictureUrl] = update.pictureUrl
                it[VehiclesTable.pictureStorageKey] = update.pictureStorageKey
                it[VehiclesTable.photoConsentAttestedAt] = update.photoConsentAttestedAt
                it[VehiclesTable.photoConsentAttestedByUserId] = update.photoConsentAttestedByUserId
                it[VehiclesTable.version] = VehiclesTable.version + 1L
            }.singleOrNull()
            ?.toVehicle()

    override suspend fun clearPhotoConsentAttestedBy(userId: Long): Int =
        VehiclesTable.update(
            where = { VehiclesTable.photoConsentAttestedByUserId eq userId },
        ) {
            it[VehiclesTable.photoConsentAttestedByUserId] = null
        }
}
