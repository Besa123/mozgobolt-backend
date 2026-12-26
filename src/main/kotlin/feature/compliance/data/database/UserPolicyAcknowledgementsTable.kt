/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.company.data.database.CompaniesTable
import com.mozgobolt.feature.compliance.domain.model.ComplianceConstraints
import com.mozgobolt.feature.user.data.database.UsersTable
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.inList

/**
 * Written proof that a driver/vendor acknowledged a specific version of a company's
 * workplace tracking notice (`Mt. §§ 9(2), 11/A(1), 22(2)a), 24(4)`).
 */
data object UserPolicyAcknowledgementsTable : LongIdTable("user_policy_acknowledgements") {
    val userId =
        long("user_id")
            .references(
                UsersTable.id,
                onDelete = ReferenceOption.CASCADE,
                onUpdate = ReferenceOption.RESTRICT,
            )
    val companyId =
        long("company_id")
            .references(
                CompaniesTable.id,
                onDelete = ReferenceOption.CASCADE,
                onUpdate = ReferenceOption.RESTRICT,
            ).index()
    val actorCapacity = varchar("actor_capacity", ComplianceConstraints.ACTOR_CAPACITY_MAX_LENGTH)
    val legalDocumentVersionId =
        long("legal_document_version_id")
            .references(
                LegalDocumentVersionsTable.id,
                onDelete = ReferenceOption.RESTRICT,
                onUpdate = ReferenceOption.RESTRICT,
            ).index()
    val noticeSha256 = varchar("notice_sha256", ComplianceConstraints.CONTENT_SHA256_LENGTH)
    val acknowledgedAt = timestamptz("acknowledged_at")

    init {
        uniqueIndex("user_policy_ack_user_company_doc_uq", userId, companyId, legalDocumentVersionId)
        check("user_policy_acknowledgements_actor_capacity_check") {
            actorCapacity inList ComplianceConstraints.ALLOWED_ACTOR_CAPACITIES
        }
    }
}
