/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.domain.model

import java.time.Instant

data class ProximityNotificationRecord(
    val id: Long,
    val buyerUserId: Long,
    val savedLocationId: Long,
    val vehicleId: Long,
    val currentlyInside: Boolean,
    val lastAttemptedAt: Instant,
)
