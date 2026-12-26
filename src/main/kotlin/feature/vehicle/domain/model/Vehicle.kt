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
    val quarantinedAt: Instant? = null,
    val quarantineReasonCode: String? = null,
    val quarantineAuthorityRef: String? = null,
    val photoConsentAttestedAt: Instant? = null,
    val photoConsentAttestedByUserId: Long? = null,
) {
    val isQuarantined: Boolean
        get() = quarantinedAt != null

    val isVisible: Boolean
        get() = archivedAt == null && !isQuarantined
}

data class UpdateVehiclePictureWithConsent(
    val vehicleId: Long,
    val pictureUrl: String?,
    val pictureStorageKey: String?,
    val expectedVersion: Long?,
    val photoConsentAttestedAt: Instant,
    val photoConsentAttestedByUserId: Long,
)
