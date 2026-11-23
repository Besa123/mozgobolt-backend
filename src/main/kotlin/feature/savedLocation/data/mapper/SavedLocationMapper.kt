/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.savedLocation.data.mapper

import com.mozgobolt.feature.savedLocation.data.database.UserSavedLocationEntity
import com.mozgobolt.feature.savedLocation.data.database.UserSavedLocationsTable
import com.mozgobolt.feature.savedLocation.domain.model.UserSavedLocation
import org.jetbrains.exposed.v1.core.ResultRow

fun UserSavedLocationEntity.toUserSavedLocation() =
    UserSavedLocation(
        id = id.value,
        userId = userId,
        label = label,
        latitude = latitude.toDouble(),
        longitude = longitude.toDouble(),
        radiusKm = radiusKm.toDouble(),
        createdAt = createdAt,
    )

fun ResultRow.toUserSavedLocation() =
    UserSavedLocation(
        id = this[UserSavedLocationsTable.id].value,
        userId = this[UserSavedLocationsTable.userId],
        label = this[UserSavedLocationsTable.label],
        latitude = this[UserSavedLocationsTable.latitude].toDouble(),
        longitude = this[UserSavedLocationsTable.longitude].toDouble(),
        radiusKm = this[UserSavedLocationsTable.radiusKm].toDouble(),
        createdAt = this[UserSavedLocationsTable.createdAt],
    )
