/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.domain

import com.mozgobolt.feature.compliance.domain.model.ConsentAction
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import com.mozgobolt.feature.compliance.domain.model.ConsentRecord
import com.mozgobolt.feature.compliance.domain.model.InsertPolicyAcknowledgement
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentType
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentVersion
import com.mozgobolt.feature.compliance.domain.model.UserPolicyAcknowledgement
import java.time.Instant

/** Persistence boundary for frozen legal document versions and the append-only consent ledger. */
interface ComplianceRepository {
    /** Returns the latest effective document version (`effectiveAt <= now`) per `(docType, language)`. */
    suspend fun findCurrentDocuments(language: String?): List<LegalDocumentVersion>

    /** Returns the latest effective document versions (`effectiveAt <= now`) for [docType], per language. */
    suspend fun findCurrentDocumentsByType(
        docType: LegalDocumentType,
        language: String? = null,
    ): List<LegalDocumentVersion> = emptyList()

    /** Returns the frozen legal document version for [id], or `null` when absent. */
    suspend fun findDocumentById(id: Long): LegalDocumentVersion?

    /** Appends an immutable consent event row to the ledger. */
    @Suppress("LongParameterList")
    suspend fun appendConsentRecord(
        userId: Long,
        purpose: ConsentPurpose,
        action: ConsentAction,
        legalDocumentVersionId: Long,
        uiSurface: String,
        method: String,
        occurredAt: Instant,
        expiresAt: Instant?,
    ): ConsentRecord

    /** Returns the latest consent record per [ConsentPurpose] for [userId]. */
    suspend fun findLatestConsentByUser(userId: Long): List<ConsentRecord>

    /** Returns the latest consent record for [userId] and [purpose], or `null` if never recorded. */
    suspend fun findLatestConsentForPurpose(
        userId: Long,
        purpose: ConsentPurpose,
    ): ConsentRecord?

    /** Finds an existing tracking-notice acknowledgement for `(userId, companyId, legalDocumentVersionId)`. */
    suspend fun findAcknowledgement(
        userId: Long,
        companyId: Long,
        legalDocumentVersionId: Long,
    ): UserPolicyAcknowledgement? = null

    /** Lists acknowledgements for [userId] in [companyId] matching any of [legalDocumentVersionIds]. */
    suspend fun findAcknowledgementsForDocumentIds(
        userId: Long,
        companyId: Long,
        legalDocumentVersionIds: List<Long>,
    ): List<UserPolicyAcknowledgement> = emptyList()

    /** Idempotently records a tracking-notice acknowledgement for `(userId, companyId, legalDocumentVersionId)`. */
    suspend fun insertAcknowledgementIfAbsent(
        acknowledgement: InsertPolicyAcknowledgement,
    ): UserPolicyAcknowledgement = error("insertAcknowledgementIfAbsent not implemented")
}
