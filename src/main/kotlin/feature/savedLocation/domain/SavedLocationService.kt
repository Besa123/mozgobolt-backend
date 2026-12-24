/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.savedLocation.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.DEFAULT_MAX_PAGE_SIZE
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.feature.savedLocation.domain.model.SavedLocationError
import com.mozgobolt.feature.savedLocation.domain.model.UserSavedLocation

/** Use cases for managing a user's saved map locations. */
interface SavedLocationService {
    /** Creates a saved location with its alert radius. */
    suspend fun createSavedLocation(
        userId: Long,
        label: String,
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): AppResult<UserSavedLocation, SavedLocationError>

    /** Lists a keyset-paginated slice of saved locations belonging to the user. */
    suspend fun listSavedLocations(
        userId: Long,
        maxPageSize: Int = DEFAULT_MAX_PAGE_SIZE,
        cursor: IdKeysetCursor? = null,
    ): PageResult<UserSavedLocation>

    /** Deletes one saved location owned by the user. */
    suspend fun deleteSavedLocation(
        userId: Long,
        savedLocationId: Long,
    ): AppResult<Unit, SavedLocationError>
}
