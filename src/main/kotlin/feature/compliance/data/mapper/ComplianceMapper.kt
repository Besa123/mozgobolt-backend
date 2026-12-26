/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.data.mapper

import com.mozgobolt.feature.compliance.data.database.ConsentRecordsTable
import com.mozgobolt.feature.compliance.data.database.LegalDocumentVersionsTable
import com.mozgobolt.feature.compliance.data.database.UserPolicyAcknowledgementsTable
import com.mozgobolt.feature.compliance.domain.model.ConsentRecord
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentVersion
import com.mozgobolt.feature.compliance.domain.model.UserPolicyAcknowledgement
import org.jetbrains.exposed.v1.core.ResultRow

fun ResultRow.toLegalDocumentVersion(): LegalDocumentVersion =
    LegalDocumentVersion(
        id = this[LegalDocumentVersionsTable.id].value,
        docType = this[LegalDocumentVersionsTable.docType],
        language = this[LegalDocumentVersionsTable.language],
        version = this[LegalDocumentVersionsTable.version],
        contentSha256 = this[LegalDocumentVersionsTable.contentSha256],
        contentText = this[LegalDocumentVersionsTable.contentText],
        effectiveAt = this[LegalDocumentVersionsTable.effectiveAt],
    )

fun ResultRow.toConsentRecord(): ConsentRecord =
    ConsentRecord(
        id = this[ConsentRecordsTable.id].value,
        userId = this[ConsentRecordsTable.userId],
        purpose = this[ConsentRecordsTable.purpose],
        action = this[ConsentRecordsTable.action],
        legalDocumentVersionId = this[ConsentRecordsTable.legalDocumentVersionId],
        uiSurface = this[ConsentRecordsTable.uiSurface],
        method = this[ConsentRecordsTable.method],
        occurredAt = this[ConsentRecordsTable.occurredAt],
        expiresAt = this[ConsentRecordsTable.expiresAt],
    )

fun ResultRow.toUserPolicyAcknowledgement(): UserPolicyAcknowledgement =
    UserPolicyAcknowledgement(
        id = this[UserPolicyAcknowledgementsTable.id].value,
        userId = this[UserPolicyAcknowledgementsTable.userId],
        companyId = this[UserPolicyAcknowledgementsTable.companyId],
        actorCapacity = this[UserPolicyAcknowledgementsTable.actorCapacity],
        legalDocumentVersionId = this[UserPolicyAcknowledgementsTable.legalDocumentVersionId],
        noticeSha256 = this[UserPolicyAcknowledgementsTable.noticeSha256],
        acknowledgedAt = this[UserPolicyAcknowledgementsTable.acknowledgedAt],
    )
