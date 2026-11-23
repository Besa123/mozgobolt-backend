/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.savedLocation.domain.model

import java.time.Instant

data class UserSavedLocation(
    val id: Long,
    val userId: Long,
    val label: String,
    val latitude: Double,
    val longitude: Double,
    val radiusKm: Double,
    val createdAt: Instant,
)
