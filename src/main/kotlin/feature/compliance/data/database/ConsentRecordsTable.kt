/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.compliance.domain.model.ComplianceConstraints
import com.mozgobolt.feature.compliance.domain.model.ConsentAction
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import com.mozgobolt.feature.user.data.database.UsersTable
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.inList

/**
 * Append-only GDPR consent ledger (`GDPR Art. 7`, `EDPB 5/2020`).
 *
 * Immutability is enforced by a `BEFORE UPDATE OR DELETE` PostgreSQL trigger in
 * `V1__init_schema.sql`.
 */
data object ConsentRecordsTable : LongIdTable("consent_records") {
    val userId =
        long("user_id")
            .references(
                UsersTable.id,
                onDelete = ReferenceOption.CASCADE,
                onUpdate = ReferenceOption.RESTRICT,
            )
    val purpose = enumerationByName<ConsentPurpose>("purpose", ComplianceConstraints.PURPOSE_COLUMN_LENGTH)
    val action = enumerationByName<ConsentAction>("action", ComplianceConstraints.ACTION_COLUMN_LENGTH)
    val legalDocumentVersionId =
        long("legal_document_version_id")
            .references(
                LegalDocumentVersionsTable.id,
                onDelete = ReferenceOption.RESTRICT,
                onUpdate = ReferenceOption.RESTRICT,
            ).index()
    val uiSurface = varchar("ui_surface", ComplianceConstraints.UI_SURFACE_MAX_LENGTH)
    val method = varchar("method", ComplianceConstraints.METHOD_MAX_LENGTH)
    val occurredAt = timestamptz("occurred_at")
    val expiresAt = timestamptz("expires_at").nullable()

    init {
        check("consent_records_purpose_check") {
            purpose inList ConsentPurpose.entries
        }
        check("consent_records_action_check") {
            action inList ConsentAction.entries
        }
        index("consent_records_user_purpose_occurred_idx", false, userId, purpose, occurredAt)
    }
}
