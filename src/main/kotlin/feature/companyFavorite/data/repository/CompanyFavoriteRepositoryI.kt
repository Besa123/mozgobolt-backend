/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.companyFavorite.data.repository

import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.pageResultFromOversized
import com.mozgobolt.feature.companyFavorite.data.database.CompanyFavoritesTable
import com.mozgobolt.feature.companyFavorite.data.mapper.toCompanyFavorite
import com.mozgobolt.feature.companyFavorite.domain.CompanyFavoriteRepository
import com.mozgobolt.feature.companyFavorite.domain.model.CompanyFavorite
import com.mozgobolt.feature.user.data.database.UsersTable
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import java.time.Instant

class CompanyFavoriteRepositoryI : CompanyFavoriteRepository {
    // insertIgnore (Postgres `ON CONFLICT DO NOTHING`), not a caught unique-constraint exception:
    // a violation aborts the *entire* Postgres transaction, so this must never raise the error in
    // the first place — same proven pattern as CompanyMembershipRepositoryI.addIfAbsent.
    override suspend fun addIfAbsent(
        userId: Long,
        companyId: Long,
    ): CompanyFavorite? {
        val insertedCount =
            CompanyFavoritesTable
                .insertIgnore {
                    it[CompanyFavoritesTable.userId] = userId
                    it[CompanyFavoritesTable.companyId] = companyId
                    it[CompanyFavoritesTable.createdAt] = Instant.now()
                }.insertedCount

        return insertedCount.takeIf { it > 0 }?.let { find(userId, companyId) }
    }

    override suspend fun remove(
        userId: Long,
        companyId: Long,
    ): Boolean =
        CompanyFavoritesTable.deleteWhere {
            (CompanyFavoritesTable.userId eq userId) and (CompanyFavoritesTable.companyId eq companyId)
        } > 0

    override suspend fun findAllForUser(userId: Long): List<CompanyFavorite> =
        CompanyFavoritesTable
            .select(COMPANY_FAVORITE_COLUMNS)
            .where { CompanyFavoritesTable.userId eq userId }
            .orderBy(CompanyFavoritesTable.companyId to SortOrder.ASC)
            .map { it.toCompanyFavorite() }

    override suspend fun findPageForUser(
        userId: Long,
        limit: Int,
        cursor: IdKeysetCursor?,
    ): PageResult<CompanyFavorite> {
        val query =
            CompanyFavoritesTable
                .select(COMPANY_FAVORITE_COLUMNS)
                .where { CompanyFavoritesTable.userId eq userId }
        cursor?.let { seek ->
            query.andWhere { CompanyFavoritesTable.companyId greater seek.id }
        }
        val rows =
            query
                .orderBy(CompanyFavoritesTable.companyId to SortOrder.ASC)
                .limit(limit + 1)
                .map { it.toCompanyFavorite() }
        return pageResultFromOversized(rows, limit)
    }

    override suspend fun findUserIdsFavoritingCompany(companyId: Long): List<Long> =
        CompanyFavoritesTable
            .select(CompanyFavoritesTable.userId)
            .where { CompanyFavoritesTable.companyId eq companyId }
            .orderBy(CompanyFavoritesTable.userId to SortOrder.ASC)
            .map { it[CompanyFavoritesTable.userId] }

    override suspend fun exists(
        userId: Long,
        companyId: Long,
    ): Boolean =
        !CompanyFavoritesTable
            .select(CompanyFavoritesTable.companyId)
            .where { (CompanyFavoritesTable.userId eq userId) and (CompanyFavoritesTable.companyId eq companyId) }
            .limit(1)
            .empty()

    override suspend fun countForUserForUpdate(userId: Long): Long {
        val lockedUser =
            UsersTable
                .select(UsersTable.id)
                .where { UsersTable.id eq userId }
                .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
                .singleOrNull()
        if (lockedUser == null) return 0L
        return CompanyFavoritesTable
            .select(CompanyFavoritesTable.companyId)
            .where { CompanyFavoritesTable.userId eq userId }
            .count()
    }

    private fun find(
        userId: Long,
        companyId: Long,
    ): CompanyFavorite? =
        CompanyFavoritesTable
            .select(COMPANY_FAVORITE_COLUMNS)
            .where { (CompanyFavoritesTable.userId eq userId) and (CompanyFavoritesTable.companyId eq companyId) }
            .singleOrNull()
            ?.toCompanyFavorite()

    private companion object {
        private val COMPANY_FAVORITE_COLUMNS =
            listOf(
                CompanyFavoritesTable.userId,
                CompanyFavoritesTable.companyId,
                CompanyFavoritesTable.createdAt,
            )
    }
}
