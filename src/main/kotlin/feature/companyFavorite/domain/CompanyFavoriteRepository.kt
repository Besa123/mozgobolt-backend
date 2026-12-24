/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.companyFavorite.domain

import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.feature.companyFavorite.domain.model.CompanyFavorite

/** Persistence operations for company favorites. */
interface CompanyFavoriteRepository {
    /**
     * `null` means this (userId, companyId) pair was already favorited — the DB's
     * `UNIQUE(user_id, company_id)` index is the actual guard, mirroring
     * [com.mozgobolt.feature.company.domain.CompanyMembershipRepository.addIfAbsent]'s contract.
     * The caller treats this as a no-op success, not an error — favoriting is idempotent.
     */
    suspend fun addIfAbsent(
        userId: Long,
        companyId: Long,
    ): CompanyFavorite?

    /** Returns whether a row was actually removed, so the caller can skip recording a sync
     * change for an un-favorite that had nothing to do. */
    suspend fun remove(
        userId: Long,
        companyId: Long,
    ): Boolean

    /** Lists the companies favorited by [userId]. */
    suspend fun findAllForUser(userId: Long): List<CompanyFavorite>

    /** Lists a keyset-paginated slice of companies favorited by [userId] ordered by `companyId` ascending. */
    suspend fun findPageForUser(
        userId: Long,
        limit: Int,
        cursor: IdKeysetCursor? = null,
    ): PageResult<CompanyFavorite>

    /** Every user id that has favorited [companyId], backed by the index on `company_favorites(company_id)`. */
    suspend fun findUserIdsFavoritingCompany(companyId: Long): List<Long>

    /** Reports whether [userId] already favorites [companyId]. */
    suspend fun exists(
        userId: Long,
        companyId: Long,
    ): Boolean = false

    /** Locks [userId]'s user row (`FOR NO KEY UPDATE`) and returns their current favorite count. */
    suspend fun countForUserForUpdate(userId: Long): Long = 0L
}
