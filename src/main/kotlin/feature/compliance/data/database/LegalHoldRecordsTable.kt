/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.compliance.domain.model.ComplianceConstraints
import com.mozgobolt.feature.compliance.domain.model.LegalHoldType
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.inList

/**
 * Statutory legal holds (`Infotv. § 61(6)-(7)`, `GDPR Art. 17(3)(e)`, `EDPB 1/2022`).
 *
 * Purgers and erasure workflows consult this table before deleting data or dropping partitions.
 */
data object LegalHoldRecordsTable : LongIdTable("legal_hold_records") {
    val holdType = enumerationByName<LegalHoldType>("hold_type", ComplianceConstraints.HOLD_TYPE_COLUMN_LENGTH)
    val subjectUserId = long("subject_user_id").nullable()
    val companyId = long("company_id").nullable()
    val vehicleId = long("vehicle_id").nullable()
    val referenceId = varchar("reference_id", ComplianceConstraints.LEGAL_HOLD_REFERENCE_ID_MAX_LENGTH)
    val holdExpiresAt = timestamptz("hold_expires_at").nullable()
    val createdAt = timestamptz("created_at")
    val releasedAt = timestamptz("released_at").nullable()

    init {
        check("legal_hold_records_hold_type_check") {
            holdType inList LegalHoldType.entries
        }
        index("legal_hold_records_subject_released_idx", false, subjectUserId, releasedAt)
        index("legal_hold_records_released_expires_idx", false, releasedAt, holdExpiresAt)
    }
}
