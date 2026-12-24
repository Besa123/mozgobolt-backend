/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.savedLocation.data.repository

import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.pageResultFromOversized
import com.mozgobolt.feature.savedLocation.data.database.UserSavedLocationEntity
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
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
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
        val entity =
            UserSavedLocationEntity.new {
                this.userId = userId
                this.label = label
                this.latitude = BigDecimal.valueOf(latitude)
                this.longitude = BigDecimal.valueOf(longitude)
                this.radiusKm = BigDecimal.valueOf(radiusKm)
                this.createdAt = Instant.now()
            }
        return entity.toUserSavedLocation()
    }

    override suspend fun findById(id: Long): UserSavedLocation? =
        UserSavedLocationEntity.findById(id)?.toUserSavedLocation()

    override suspend fun findAllForUser(userId: Long): List<UserSavedLocation> =
        UserSavedLocationEntity
            .find { UserSavedLocationsTable.userId eq userId }
            .map { it.toUserSavedLocation() }

    override suspend fun countForUser(userId: Long): Long {
        UsersTable
            .select(UsersTable.id)
            .where { UsersTable.id eq userId }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
            .singleOrNull() ?: return 0L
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
                .selectAll()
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
        return UserSavedLocationEntity
            .find { UserSavedLocationsTable.userId inList userIds }
            .map { it.toUserSavedLocation() }
    }
}
