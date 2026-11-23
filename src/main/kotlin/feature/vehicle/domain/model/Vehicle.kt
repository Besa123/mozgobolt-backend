/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.domain.model

import java.time.Instant

data class Vehicle(
    val id: Long,
    val companyId: Long,
    val label: String,
    val licensePlate: String,
    val pictureUrl: String?,
    val createdAt: Instant,
    val archivedAt: Instant? = null,
    val pictureStorageKey: String? = null,
    val version: Long = 1L,
)
