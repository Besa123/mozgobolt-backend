/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.savedLocation.data.repository

import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.pageResultFromOversized
import com.mozgobolt.feature.savedLocation.data.database.UserSavedLocationsTable
import com.mozgobolt.feature.savedLocation.data.mapper.toUserSavedLocation
import com.mozgobolt.feature.savedLocation.domain.SavedLocationRepository
import com.mozgobolt.feature.savedLocation.domain.model.UserSavedLocation
import com.mozgobolt.feature.user.data.database.UsersTable
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import java.math.BigDecimal
import java.time.Instant

class SavedLocationRepositoryI : SavedLocationRepository {
    override suspend fun create(
        userId: Long,
        label: String,
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): UserSavedLocation {
        val createdAt = Instant.now()
        val id =
            UserSavedLocationsTable.insertAndGetId {
                it[UserSavedLocationsTable.userId] = userId
                it[UserSavedLocationsTable.label] = label
                it[UserSavedLocationsTable.latitude] = BigDecimal.valueOf(latitude)
                it[UserSavedLocationsTable.longitude] = BigDecimal.valueOf(longitude)
                it[UserSavedLocationsTable.radiusKm] = BigDecimal.valueOf(radiusKm)
                it[UserSavedLocationsTable.createdAt] = createdAt
            }
        return UserSavedLocation(
            id = id.value,
            userId = userId,
            label = label,
            latitude = latitude,
            longitude = longitude,
            radiusKm = radiusKm,
            createdAt = createdAt,
        )
    }

    override suspend fun findById(id: Long): UserSavedLocation? =
        UserSavedLocationsTable
            .select(SAVED_LOCATION_COLUMNS)
            .where { UserSavedLocationsTable.id eq id }
            .singleOrNull()
            ?.toUserSavedLocation()

    override suspend fun findAllForUser(userId: Long): List<UserSavedLocation> =
        UserSavedLocationsTable
            .select(SAVED_LOCATION_COLUMNS)
            .where { UserSavedLocationsTable.userId eq userId }
            .orderBy(UserSavedLocationsTable.id to SortOrder.ASC)
            .map { it.toUserSavedLocation() }

    override suspend fun countForUserForUpdate(userId: Long): Long {
        val lockedUser =
            UsersTable
                .select(UsersTable.id)
                .where { UsersTable.id eq userId }
                .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
                .singleOrNull()
        if (lockedUser == null) return 0L
        return UserSavedLocationsTable
            .select(UserSavedLocationsTable.id)
            .where { UserSavedLocationsTable.userId eq userId }
            .count()
    }

    override suspend fun findPageForUser(
        userId: Long,
        limit: Int,
        cursor: IdKeysetCursor?,
    ): PageResult<UserSavedLocation> {
        val query =
            UserSavedLocationsTable
                .select(SAVED_LOCATION_COLUMNS)
                .where { UserSavedLocationsTable.userId eq userId }
        cursor?.let { seek ->
            query.andWhere { UserSavedLocationsTable.id greater seek.id }
        }
        val rows =
            query
                .orderBy(UserSavedLocationsTable.id to SortOrder.ASC)
                .limit(limit + 1)
                .map { it.toUserSavedLocation() }
        return pageResultFromOversized(rows, limit)
    }

    override suspend fun delete(id: Long): Boolean =
        UserSavedLocationsTable.deleteWhere { UserSavedLocationsTable.id eq id } > 0

    override suspend fun findAllForUsers(userIds: Collection<Long>): List<UserSavedLocation> {
        if (userIds.isEmpty()) return emptyList()
        return UserSavedLocationsTable
            .select(SAVED_LOCATION_COLUMNS)
            .where { UserSavedLocationsTable.userId inList userIds }
            .orderBy(UserSavedLocationsTable.id to SortOrder.ASC)
            .map { it.toUserSavedLocation() }
    }

    private companion object {
        private val SAVED_LOCATION_COLUMNS =
            listOf(
                UserSavedLocationsTable.id,
                UserSavedLocationsTable.userId,
                UserSavedLocationsTable.label,
                UserSavedLocationsTable.latitude,
                UserSavedLocationsTable.longitude,
                UserSavedLocationsTable.radiusKm,
                UserSavedLocationsTable.createdAt,
            )
    }
}
