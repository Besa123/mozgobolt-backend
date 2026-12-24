/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.data.repository

import com.mozgobolt.feature.company.data.database.CompaniesTable
import com.mozgobolt.feature.companyFavorite.data.database.CompanyFavoritesTable
import com.mozgobolt.feature.proximityNotification.domain.ProximityAlertCandidateRepository
import com.mozgobolt.feature.proximityNotification.domain.ProximityBoundingBox
import com.mozgobolt.feature.savedLocation.data.database.UserSavedLocationsTable
import com.mozgobolt.feature.savedLocation.domain.model.UserSavedLocation
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.domain.model.UserRole
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import java.math.BigDecimal

private const val MAX_SAVED_LOCATION_CANDIDATES_PER_COMPANY = 1_000

class ProximityAlertCandidateRepositoryI : ProximityAlertCandidateRepository {
    override suspend fun findSavedLocationsForCompany(companyId: Long): List<UserSavedLocation> =
        findSavedLocationsForCompany(companyId = companyId, boundingBox = null)

    override suspend fun findSavedLocationsForCompany(
        companyId: Long,
        boundingBox: ProximityBoundingBox?,
    ): List<UserSavedLocation> {
        val query =
            CompanyFavoritesTable
                .join(
                    otherTable = UsersTable,
                    joinType = JoinType.INNER,
                    onColumn = CompanyFavoritesTable.userId,
                    otherColumn = UsersTable.id,
                ).join(
                    otherTable = UserSavedLocationsTable,
                    joinType = JoinType.INNER,
                    onColumn = CompanyFavoritesTable.userId,
                    otherColumn = UserSavedLocationsTable.userId,
                ).select(
                    UserSavedLocationsTable.id,
                    UserSavedLocationsTable.userId,
                    UserSavedLocationsTable.label,
                    UserSavedLocationsTable.latitude,
                    UserSavedLocationsTable.longitude,
                    UserSavedLocationsTable.radiusKm,
                    UserSavedLocationsTable.createdAt,
                ).where {
                    (CompanyFavoritesTable.companyId eq companyId) and (UsersTable.role eq UserRole.BUYER)
                }
        boundingBox?.let { box ->
            query.andWhere {
                (UserSavedLocationsTable.latitude greaterEq BigDecimal.valueOf(box.minLatitude)) and
                    (UserSavedLocationsTable.latitude lessEq BigDecimal.valueOf(box.maxLatitude))
            }
            if (box.minLongitude <= box.maxLongitude) {
                query.andWhere {
                    (UserSavedLocationsTable.longitude greaterEq BigDecimal.valueOf(box.minLongitude)) and
                        (UserSavedLocationsTable.longitude lessEq BigDecimal.valueOf(box.maxLongitude))
                }
            } else {
                query.andWhere {
                    (UserSavedLocationsTable.longitude greaterEq BigDecimal.valueOf(box.minLongitude)) or
                        (UserSavedLocationsTable.longitude lessEq BigDecimal.valueOf(box.maxLongitude))
                }
            }
        }
        return query
            .orderBy(UserSavedLocationsTable.id to SortOrder.ASC)
            .limit(MAX_SAVED_LOCATION_CANDIDATES_PER_COMPANY)
            .map { row ->
                UserSavedLocation(
                    id = row[UserSavedLocationsTable.id].value,
                    userId = row[UserSavedLocationsTable.userId],
                    label = row[UserSavedLocationsTable.label],
                    latitude = row[UserSavedLocationsTable.latitude].toDouble(),
                    longitude = row[UserSavedLocationsTable.longitude].toDouble(),
                    radiusKm = row[UserSavedLocationsTable.radiusKm].toDouble(),
                    createdAt = row[UserSavedLocationsTable.createdAt],
                )
            }
    }

    override suspend fun lockCurrentSavedLocationIdsForCompany(
        companyId: Long,
        candidateIds: Set<Long>,
    ): Set<Long> {
        if (candidateIds.isEmpty()) return emptySet()

        val hasCompany =
            CompaniesTable
                .select(CompaniesTable.id)
                .where { CompaniesTable.id eq companyId }
                .singleOrNull() != null
        if (!hasCompany) return emptySet()

        return candidateIds
            .sorted()
            .chunked(CANDIDATE_ID_QUERY_BATCH_SIZE)
            .flatMap { ids ->
                CompanyFavoritesTable
                    .join(
                        otherTable = UsersTable,
                        joinType = JoinType.INNER,
                        onColumn = CompanyFavoritesTable.userId,
                        otherColumn = UsersTable.id,
                    ).join(
                        otherTable = UserSavedLocationsTable,
                        joinType = JoinType.INNER,
                        onColumn = CompanyFavoritesTable.userId,
                        otherColumn = UserSavedLocationsTable.userId,
                    ).select(UserSavedLocationsTable.id)
                    .where {
                        (CompanyFavoritesTable.companyId eq companyId) and
                            (UserSavedLocationsTable.id inList ids) and
                            (UsersTable.role eq UserRole.BUYER)
                    }.orderBy(
                        CompanyFavoritesTable.userId to SortOrder.ASC,
                        CompanyFavoritesTable.companyId to SortOrder.ASC,
                        UserSavedLocationsTable.id to SortOrder.ASC,
                    ).forUpdate(ForUpdateOption.PostgreSQL.ForKeyShare(ofTables = arrayOf(CompanyFavoritesTable)))
                    .map { row -> row[UserSavedLocationsTable.id].value }
            }.toSet()
    }

    private companion object {
        const val CANDIDATE_ID_QUERY_BATCH_SIZE = 500
    }
}
