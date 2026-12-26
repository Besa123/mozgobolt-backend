/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.compliance.domain.model.ComplianceConstraints
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentType
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.inList

/**
 * Frozen legal notice and terms versions referenced by consent ledger events.
 */
data object LegalDocumentVersionsTable : LongIdTable("legal_document_versions") {
    val docType = enumerationByName<LegalDocumentType>("doc_type", ComplianceConstraints.DOC_TYPE_COLUMN_LENGTH)
    val language = varchar("language", ComplianceConstraints.LANGUAGE_MAX_LENGTH)
    val version = varchar("version", ComplianceConstraints.VERSION_MAX_LENGTH)
    val contentSha256 = varchar("content_sha256", ComplianceConstraints.CONTENT_SHA256_LENGTH)
    val contentText = text("content_text")
    val effectiveAt = timestamptz("effective_at")

    init {
        check("legal_document_versions_doc_type_check") {
            docType inList LegalDocumentType.entries
        }
        uniqueIndex("legal_document_versions_type_lang_version_uq", docType, language, version)
        index("legal_document_versions_type_lang_effective_idx", false, docType, language, effectiveAt)
    }
}
