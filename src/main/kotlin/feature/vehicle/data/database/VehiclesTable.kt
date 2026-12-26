/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.core.domain.media.IMAGE_STORAGE_KEY_MAX_LENGTH
import com.mozgobolt.core.domain.validation.DISPLAY_NAME_MAX_LENGTH
import com.mozgobolt.feature.company.data.database.CompaniesTable
import com.mozgobolt.feature.vehicle.domain.model.VehicleConstraints
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.dao.LongEntity
import org.jetbrains.exposed.v1.dao.LongEntityClass

data object VehiclesTable : LongIdTable("vehicles") {
    val companyId =
        long("company_id")
            .references(
                CompaniesTable.id,
                onDelete = ReferenceOption.CASCADE,
                onUpdate = ReferenceOption.RESTRICT,
            )
    val label = varchar("label", DISPLAY_NAME_MAX_LENGTH)
    val licensePlate = varchar("license_plate", VehicleConstraints.LICENSE_PLATE_MAX_LENGTH)
    val pictureUrl = text("picture_url").nullable()
    val pictureStorageKey = varchar("picture_storage_key", IMAGE_STORAGE_KEY_MAX_LENGTH).nullable()
    val createdAt = timestamptz("created_at")
    val archivedAt = timestamptz("archived_at").nullable()
    val version = long("version").default(1L)
    val quarantinedAt = timestamptz("quarantined_at").nullable()
    val quarantineReasonCode =
        varchar("quarantine_reason_code", VehicleConstraints.QUARANTINE_REASON_CODE_MAX_LENGTH).nullable()
    val quarantineAuthorityRef =
        varchar("quarantine_authority_ref", VehicleConstraints.QUARANTINE_AUTHORITY_REF_MAX_LENGTH).nullable()
    val photoConsentAttestedAt = timestamptz("photo_consent_attested_at").nullable()
    val photoConsentAttestedByUserId = long("photo_consent_attested_by_user_id").nullable()

    init {
        uniqueIndex(companyId, licensePlate)
        index(
            "vehicles_company_id_active_id_idx",
            false,
            companyId,
            id,
            filterCondition = { archivedAt.isNull() },
        )
        check("vehicles_version_positive_check") {
            version greaterEq 1L
        }
    }
}

class VehicleEntity(
    id: EntityID<Long>,
) : LongEntity(id) {
    var companyId by VehiclesTable.companyId
    var label by VehiclesTable.label
    var licensePlate by VehiclesTable.licensePlate
    var pictureUrl by VehiclesTable.pictureUrl
    var pictureStorageKey by VehiclesTable.pictureStorageKey
    var createdAt by VehiclesTable.createdAt
    var archivedAt by VehiclesTable.archivedAt
    var version by VehiclesTable.version
    var quarantinedAt by VehiclesTable.quarantinedAt
    var quarantineReasonCode by VehiclesTable.quarantineReasonCode
    var quarantineAuthorityRef by VehiclesTable.quarantineAuthorityRef
    var photoConsentAttestedAt by VehiclesTable.photoConsentAttestedAt
    var photoConsentAttestedByUserId by VehiclesTable.photoConsentAttestedByUserId

    companion object : LongEntityClass<VehicleEntity>(VehiclesTable)
}
