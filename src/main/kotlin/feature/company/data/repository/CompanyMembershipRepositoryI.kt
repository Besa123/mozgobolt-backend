/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.data.repository

import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.core.domain.pagination.JoinedAtIdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.pageResultFromOversized
import com.mozgobolt.feature.company.data.database.CompaniesTable
import com.mozgobolt.feature.company.data.database.CompanyMembershipsTable
import com.mozgobolt.feature.company.data.mapper.toCompanyMembership
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.model.CompanyMemberSummary
import com.mozgobolt.feature.company.domain.model.CompanyMembership
import com.mozgobolt.feature.company.domain.model.CompanyMembershipSummary
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.user.data.database.UsersTable
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update

class CompanyMembershipRepositoryI : CompanyMembershipRepository {
    // insertIgnore (Postgres `ON CONFLICT DO NOTHING`), not a caught unique-constraint exception:
    // a violation aborts the *entire* Postgres transaction, so this must never raise the error in
    // the first place — same proven pattern as VehicleAssignmentRepositoryI.startAssignment.
    override suspend fun addIfAbsent(
        companyId: Long,
        userId: Long,
        role: CompanyRole,
    ): CompanyMembership? {
        val joinedAt = PostgresDatabaseClock.now()
        val insertedCount =
            CompanyMembershipsTable
                .insertIgnore {
                    it[CompanyMembershipsTable.companyId] = companyId
                    it[CompanyMembershipsTable.userId] = userId
                    it[CompanyMembershipsTable.role] = role
                    it[CompanyMembershipsTable.joinedAt] = joinedAt
                }.insertedCount

        return insertedCount.takeIf { it > 0 }?.let { find(companyId, userId) }
    }

    override suspend fun find(
        companyId: Long,
        userId: Long,
    ): CompanyMembership? =
        CompanyMembershipsTable
            .select(
                CompanyMembershipsTable.id,
                CompanyMembershipsTable.companyId,
                CompanyMembershipsTable.userId,
                CompanyMembershipsTable.role,
                CompanyMembershipsTable.joinedAt,
            ).where {
                (CompanyMembershipsTable.companyId eq companyId) and (CompanyMembershipsTable.userId eq userId)
            }.singleOrNull()
            ?.toCompanyMembership()

    override suspend fun findAllForCompany(companyId: Long): List<CompanyMemberSummary> =
        (CompanyMembershipsTable innerJoin UsersTable)
            .select(
                CompanyMembershipsTable.id,
                CompanyMembershipsTable.userId,
                UsersTable.name,
                CompanyMembershipsTable.role,
                CompanyMembershipsTable.joinedAt,
            ).where { CompanyMembershipsTable.companyId eq companyId }
            .orderBy(CompanyMembershipsTable.joinedAt to SortOrder.ASC, CompanyMembershipsTable.id to SortOrder.ASC)
            .map { row ->
                CompanyMemberSummary(
                    userId = row[CompanyMembershipsTable.userId],
                    name = row[UsersTable.name],
                    role = row[CompanyMembershipsTable.role],
                    membershipId = row[CompanyMembershipsTable.id].value,
                    joinedAt = row[CompanyMembershipsTable.joinedAt],
                )
            }

    override suspend fun findPageForCompany(
        companyId: Long,
        limit: Int,
        cursor: JoinedAtIdKeysetCursor?,
    ): PageResult<CompanyMemberSummary> {
        val query =
            (CompanyMembershipsTable innerJoin UsersTable)
                .select(
                    CompanyMembershipsTable.id,
                    CompanyMembershipsTable.userId,
                    UsersTable.name,
                    CompanyMembershipsTable.role,
                    CompanyMembershipsTable.joinedAt,
                ).where { CompanyMembershipsTable.companyId eq companyId }
        cursor?.let { seek ->
            query.andWhere { joinedAtIdSeekPredicate(seek) }
        }
        val rows =
            query
                .orderBy(CompanyMembershipsTable.joinedAt to SortOrder.ASC, CompanyMembershipsTable.id to SortOrder.ASC)
                .limit(limit + 1)
                .map { row ->
                    CompanyMemberSummary(
                        userId = row[CompanyMembershipsTable.userId],
                        name = row[UsersTable.name],
                        role = row[CompanyMembershipsTable.role],
                        membershipId = row[CompanyMembershipsTable.id].value,
                        joinedAt = row[CompanyMembershipsTable.joinedAt],
                    )
                }
        return pageResultFromOversized(rows, limit)
    }

    override suspend fun findUserIdsForCompany(
        companyId: Long,
        role: CompanyRole?,
    ): List<Long> {
        val query =
            CompanyMembershipsTable
                .select(CompanyMembershipsTable.userId)
                .where { CompanyMembershipsTable.companyId eq companyId }
        if (role != null) {
            query.andWhere { CompanyMembershipsTable.role eq role }
        }
        return query
            .orderBy(CompanyMembershipsTable.userId to SortOrder.ASC)
            .map { it[CompanyMembershipsTable.userId] }
    }

    override suspend fun findUserIdsForCompanies(
        companyIds: Set<Long>,
        role: CompanyRole?,
    ): Map<Long, List<Long>> {
        if (companyIds.isEmpty()) return emptyMap()

        val userIdsByCompanyId = companyIds.associateWith { mutableListOf<Long>() }
        val query =
            CompanyMembershipsTable
                .select(CompanyMembershipsTable.companyId, CompanyMembershipsTable.userId)
                .where { CompanyMembershipsTable.companyId inList companyIds }
        if (role != null) {
            query.andWhere { CompanyMembershipsTable.role eq role }
        }
        query
            .orderBy(
                CompanyMembershipsTable.companyId to SortOrder.ASC,
                CompanyMembershipsTable.userId to SortOrder.ASC,
            ).forEach { row ->
                userIdsByCompanyId
                    .getValue(row[CompanyMembershipsTable.companyId])
                    .add(row[CompanyMembershipsTable.userId])
            }

        return userIdsByCompanyId.mapValues { (_, userIds) -> userIds.toList() }
    }

    override suspend fun findCompanySummariesForUser(userId: Long): List<CompanyMembershipSummary> =
        (CompanyMembershipsTable innerJoin CompaniesTable)
            .select(
                CompanyMembershipsTable.id,
                CompanyMembershipsTable.companyId,
                CompaniesTable.name,
                CompanyMembershipsTable.role,
                CompanyMembershipsTable.joinedAt,
            ).where { CompanyMembershipsTable.userId eq userId }
            .orderBy(CompanyMembershipsTable.joinedAt to SortOrder.ASC, CompanyMembershipsTable.id to SortOrder.ASC)
            .map { row ->
                CompanyMembershipSummary(
                    companyId = row[CompanyMembershipsTable.companyId],
                    companyName = row[CompaniesTable.name],
                    membershipRole = row[CompanyMembershipsTable.role],
                    membershipId = row[CompanyMembershipsTable.id].value,
                    joinedAt = row[CompanyMembershipsTable.joinedAt],
                )
            }

    override suspend fun findCompanySummariesPageForUser(
        userId: Long,
        limit: Int,
        cursor: JoinedAtIdKeysetCursor?,
    ): PageResult<CompanyMembershipSummary> {
        val query =
            (CompanyMembershipsTable innerJoin CompaniesTable)
                .select(
                    CompanyMembershipsTable.id,
                    CompanyMembershipsTable.companyId,
                    CompaniesTable.name,
                    CompanyMembershipsTable.role,
                    CompanyMembershipsTable.joinedAt,
                ).where { CompanyMembershipsTable.userId eq userId }
        cursor?.let { seek ->
            query.andWhere { joinedAtIdSeekPredicate(seek) }
        }
        val rows =
            query
                .orderBy(CompanyMembershipsTable.joinedAt to SortOrder.ASC, CompanyMembershipsTable.id to SortOrder.ASC)
                .limit(limit + 1)
                .map { row ->
                    CompanyMembershipSummary(
                        companyId = row[CompanyMembershipsTable.companyId],
                        companyName = row[CompaniesTable.name],
                        membershipRole = row[CompanyMembershipsTable.role],
                        membershipId = row[CompanyMembershipsTable.id].value,
                        joinedAt = row[CompanyMembershipsTable.joinedAt],
                    )
                }
        return pageResultFromOversized(rows, limit)
    }

    private fun joinedAtIdSeekPredicate(cursor: JoinedAtIdKeysetCursor): Op<Boolean> =
        (CompanyMembershipsTable.joinedAt greaterEq cursor.joinedAt) and
            (
                (CompanyMembershipsTable.joinedAt greater cursor.joinedAt) or
                    (
                        (CompanyMembershipsTable.joinedAt eq cursor.joinedAt) and
                            (CompanyMembershipsTable.id greater cursor.id)
                    )
            )

    override suspend fun countAdmins(companyId: Long): Int {
        val adminCount = CompanyMembershipsTable.id.count()
        return CompanyMembershipsTable
            .select(adminCount)
            .where {
                (CompanyMembershipsTable.companyId eq companyId) and (CompanyMembershipsTable.role eq CompanyRole.ADMIN)
            }.single()[adminCount]
            .toInt()
    }

    override suspend fun countCompaniesForUserForUpdate(userId: Long): Int {
        val lockedUser =
            UsersTable
                .select(UsersTable.id)
                .where { UsersTable.id eq userId }
                .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
                .singleOrNull()
        if (lockedUser == null) return 0
        val membershipCount = CompanyMembershipsTable.id.count()
        return CompanyMembershipsTable
            .select(membershipCount)
            .where { CompanyMembershipsTable.userId eq userId }
            .single()[membershipCount]
            .toInt()
    }

    override suspend fun updateRole(
        companyId: Long,
        userId: Long,
        role: CompanyRole,
    ) {
        CompanyMembershipsTable.update(
            where = { (CompanyMembershipsTable.companyId eq companyId) and (CompanyMembershipsTable.userId eq userId) },
        ) {
            it[CompanyMembershipsTable.role] = role
        }
    }

    override suspend fun remove(
        companyId: Long,
        userId: Long,
    ) {
        CompanyMembershipsTable.deleteWhere {
            (CompanyMembershipsTable.companyId eq companyId) and (CompanyMembershipsTable.userId eq userId)
        }
    }
}
