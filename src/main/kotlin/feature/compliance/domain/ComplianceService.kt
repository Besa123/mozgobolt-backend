/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.compliance.domain.model.AcknowledgeTrackingNoticeCommand
import com.mozgobolt.feature.compliance.domain.model.ComplianceError
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import com.mozgobolt.feature.compliance.domain.model.ConsentRecord
import com.mozgobolt.feature.compliance.domain.model.CurrentConsentState
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentVersion
import com.mozgobolt.feature.compliance.domain.model.RecordConsentCommand
import com.mozgobolt.feature.compliance.domain.model.TrackingNoticeStatus
import com.mozgobolt.feature.compliance.domain.model.UserPolicyAcknowledgement

/** Application use cases for legal notice versions and GDPR consent lifecycle management. */
interface ComplianceService {
    /** Lists the latest active legal document versions, optionally filtered by [language]. */
    suspend fun listCurrentDocuments(language: String?): List<LegalDocumentVersion>

    /** Lists the current effective consent state per purpose for [userId]. */
    suspend fun listUserConsents(userId: Long): List<CurrentConsentState>

    /** Records an explicit opt-in consent grant referencing a frozen legal document version. */
    suspend fun recordConsent(command: RecordConsentCommand): AppResult<ConsentRecord, ComplianceError>

    /** Withdraws consent for [purpose] by appending a `WITHDRAWN` record referencing the prior version. */
    suspend fun withdrawConsent(
        userId: Long,
        purpose: ConsentPurpose,
        uiSurface: String,
    ): AppResult<ConsentRecord, ComplianceError>

    /** Returns the active workplace tracking notice and whether [userId] acknowledged it for [companyId]. */
    suspend fun getTrackingNoticeStatus(
        userId: Long,
        companyId: Long,
        language: String? = null,
    ): AppResult<TrackingNoticeStatus, ComplianceError> = AppResult.Error(ComplianceError.DOCUMENT_VERSION_NOT_FOUND)

    /** Records acknowledgement of the active workplace tracking notice for [command]. */
    suspend fun acknowledgeTrackingNotice(
        command: AcknowledgeTrackingNoticeCommand,
    ): AppResult<UserPolicyAcknowledgement, ComplianceError> =
        AppResult.Error(ComplianceError.DOCUMENT_VERSION_NOT_FOUND)

    /** Returns `true` if no tracking notice is active yet or [userId] acknowledged the current version. */
    suspend fun hasAcknowledgedCurrentTrackingNotice(
        userId: Long,
        companyId: Long,
    ): Boolean = true
}
