/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.data.mapper

import com.mozgobolt.feature.vehicle.data.database.VehicleEntity
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import org.jetbrains.exposed.v1.core.ResultRow

fun VehicleEntity.toVehicle() =
    Vehicle(
        id = id.value,
        companyId = companyId,
        label = label,
        licensePlate = licensePlate,
        pictureUrl = pictureUrl,
        createdAt = createdAt,
        archivedAt = archivedAt,
        pictureStorageKey = pictureStorageKey,
        version = version,
        quarantinedAt = quarantinedAt,
        quarantineReasonCode = quarantineReasonCode,
        quarantineAuthorityRef = quarantineAuthorityRef,
        photoConsentAttestedAt = photoConsentAttestedAt,
        photoConsentAttestedByUserId = photoConsentAttestedByUserId,
    )

fun ResultRow.toVehicle() =
    Vehicle(
        id = this[VehiclesTable.id].value,
        companyId = this[VehiclesTable.companyId],
        label = this[VehiclesTable.label],
        licensePlate = this[VehiclesTable.licensePlate],
        pictureUrl = this[VehiclesTable.pictureUrl],
        createdAt = this[VehiclesTable.createdAt],
        archivedAt = this[VehiclesTable.archivedAt],
        pictureStorageKey = this[VehiclesTable.pictureStorageKey],
        version = this[VehiclesTable.version],
        quarantinedAt = this[VehiclesTable.quarantinedAt],
        quarantineReasonCode = this[VehiclesTable.quarantineReasonCode],
        quarantineAuthorityRef = this[VehiclesTable.quarantineAuthorityRef],
        photoConsentAttestedAt = this[VehiclesTable.photoConsentAttestedAt],
        photoConsentAttestedByUserId = this[VehiclesTable.photoConsentAttestedByUserId],
    )
