/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.savedLocation.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.MAX_ALLOWED_PAGE_SIZE
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.feature.savedLocation.domain.SavedLocationRepository
import com.mozgobolt.feature.savedLocation.domain.SavedLocationService
import com.mozgobolt.feature.savedLocation.domain.model.SavedLocationConstraints
import com.mozgobolt.feature.savedLocation.domain.model.SavedLocationError
import com.mozgobolt.feature.savedLocation.domain.model.UserSavedLocation
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation

class SavedLocationServiceI(
    private val savedLocationRepository: SavedLocationRepository,
    private val syncService: SyncService,
    private val tx: TransactionalRunner,
) : SavedLocationService {
    override suspend fun createSavedLocation(
        userId: Long,
        label: String,
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): AppResult<UserSavedLocation, SavedLocationError> {
        val trimmedLabel = label.trim()

        return tx.transactional {
            if (savedLocationRepository.countForUserForUpdate(userId) >=
                SavedLocationConstraints.MAX_SAVED_LOCATIONS_PER_USER
            ) {
                return@transactional AppResult.Error(SavedLocationError.LIMIT_REACHED)
            }
            val savedLocation =
                savedLocationRepository.create(
                    userId = userId,
                    label = trimmedLabel,
                    latitude = latitude,
                    longitude = longitude,
                    radiusKm = radiusKm,
                )
            syncService.recordChange(
                userId = userId,
                entityType = SyncEntityType.USER_SAVED_LOCATION,
                entityId = savedLocation.id,
                operation = SyncOperation.UPSERT,
            )

            AppResult.Success(savedLocation)
        }
    }

    override suspend fun listSavedLocations(
        userId: Long,
        maxPageSize: Int,
        cursor: IdKeysetCursor?,
    ): PageResult<UserSavedLocation> {
        val boundedLimit = maxPageSize.coerceIn(1, MAX_ALLOWED_PAGE_SIZE)
        return tx.transactional { savedLocationRepository.findPageForUser(userId, boundedLimit, cursor) }
    }

    override suspend fun deleteSavedLocation(
        userId: Long,
        savedLocationId: Long,
    ): AppResult<Unit, SavedLocationError> =
        tx.transactional {
            val savedLocationOwnerId = savedLocationRepository.findById(savedLocationId)?.userId
            // Missing and foreign-owned IDs share one response; don't expose whether another user owns the ID.
            if (savedLocationOwnerId != userId) return@transactional AppResult.Error(SavedLocationError.NOT_FOUND)

            if (savedLocationRepository.delete(savedLocationId)) {
                syncService.recordChange(
                    userId = userId,
                    entityType = SyncEntityType.USER_SAVED_LOCATION,
                    entityId = savedLocationId,
                    operation = SyncOperation.DELETE,
                )
            }

            AppResult.Success(Unit)
        }
}
