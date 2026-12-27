/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.savedLocation.domain

import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.feature.savedLocation.domain.model.UserSavedLocation

/** Persistence operations for user-owned saved locations. */
interface SavedLocationRepository {
    /** Creates a saved location for [userId]. */
    suspend fun create(
        userId: Long,
        label: String,
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): UserSavedLocation

    /** Finds a saved location by its identifier. */
    suspend fun findById(id: Long): UserSavedLocation?

    /** Lists every saved location owned by [userId]. */
    suspend fun findAllForUser(userId: Long): List<UserSavedLocation>

    /** Locks the user quota scope and returns the number of saved locations owned by [userId]. */
    suspend fun countForUserForUpdate(userId: Long): Long

    /** Lists a keyset-paginated slice of saved locations owned by [userId] ordered by `id` ascending. */
    suspend fun findPageForUser(
        userId: Long,
        limit: Int,
        cursor: IdKeysetCursor? = null,
    ): PageResult<UserSavedLocation>

    /** Returns true only for the transaction that actually removed the row. */
    suspend fun delete(id: Long): Boolean

    /**
     * All saved locations belonging to any of [userIds], backed by the
     * `user_saved_locations(user_id)` index. Empty input returns an empty list without querying.
     */
    suspend fun findAllForUsers(userIds: Collection<Long>): List<UserSavedLocation>
}
