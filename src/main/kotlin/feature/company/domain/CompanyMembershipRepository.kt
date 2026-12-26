/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.domain

import com.mozgobolt.core.domain.pagination.JoinedAtIdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.feature.company.domain.model.CompanyMemberSummary
import com.mozgobolt.feature.company.domain.model.CompanyMembership
import com.mozgobolt.feature.company.domain.model.CompanyMembershipSummary
import com.mozgobolt.feature.company.domain.model.CompanyRole

/** Persistence operations for company membership and role state. */
interface CompanyMembershipRepository {
    /**
     * `null` means a concurrent request already inserted this exact (companyId, userId) pair
     * first — the DB's `UNIQUE(company_id, user_id)` index is the actual guard, mirroring
     * [com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository.startAssignment]'s
     * contract exactly. The caller turns that into
     * [com.mozgobolt.feature.company.domain.model.CompanyError.ALREADY_MEMBER] rather than letting
     * a raw constraint violation surface.
     */
    suspend fun addIfAbsent(
        companyId: Long,
        userId: Long,
        role: CompanyRole,
    ): CompanyMembership?

    /** Finds a user's membership in a company. */
    suspend fun find(
        companyId: Long,
        userId: Long,
    ): CompanyMembership?

    /** Lists the members of a company. */
    suspend fun findAllForCompany(companyId: Long): List<CompanyMemberSummary>

    /** Lists a keyset-paginated slice of a company's members ordered by `(joinedAt, id)` ascending. */
    suspend fun findPageForCompany(
        companyId: Long,
        limit: Int,
        cursor: JoinedAtIdKeysetCursor? = null,
    ): PageResult<CompanyMemberSummary>

    /** Lists the user IDs of a company's current members, optionally filtered to [role]. */
    suspend fun findUserIdsForCompany(
        companyId: Long,
        role: CompanyRole? = null,
    ): List<Long>

    /** Lists member IDs (optionally filtered to [role]) for several companies in one query when supported. */
    suspend fun findUserIdsForCompanies(
        companyIds: Set<Long>,
        role: CompanyRole? = null,
    ): Map<Long, List<Long>> {
        val userIdsByCompanyId = mutableMapOf<Long, List<Long>>()
        for (companyId in companyIds) {
            userIdsByCompanyId[companyId] = findUserIdsForCompany(companyId, role)
        }
        return userIdsByCompanyId
    }

    /** Lists the companies and roles associated with a user. */
    suspend fun findCompanySummariesForUser(userId: Long): List<CompanyMembershipSummary>

    /** Lists a keyset-paginated slice of a user's companies ordered by `(joinedAt, id)` ascending. */
    suspend fun findCompanySummariesPageForUser(
        userId: Long,
        limit: Int,
        cursor: JoinedAtIdKeysetCursor? = null,
    ): PageResult<CompanyMembershipSummary>

    /** Counts administrators currently assigned to a company. */
    suspend fun countAdmins(companyId: Long): Int

    /**
     * Acquires a transaction-scoped lock (`FOR NO KEY UPDATE`) on [userId]'s row in `users` and
     * returns how many companies the user currently belongs to.
     *
     * Lock-ordering contract: callers that also lock a `companies` row (`FOR UPDATE`) in the same
     * transaction MUST call this method first so the lock order is always `users -> companies`,
     * preventing AB/BA deadlocks between `createCompany` and `joinCompany`.
     */
    suspend fun countCompaniesForUserForUpdate(userId: Long): Int =
        error("countCompaniesForUserForUpdate not implemented")

    /** Replaces a member's role in a company. */
    suspend fun updateRole(
        companyId: Long,
        userId: Long,
        role: CompanyRole,
    )

    /** Removes a user's membership from a company. */
    suspend fun remove(
        companyId: Long,
        userId: Long,
    )
}
