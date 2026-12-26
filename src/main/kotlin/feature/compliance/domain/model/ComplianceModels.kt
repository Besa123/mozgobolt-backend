/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.domain.model

import java.time.Instant

enum class LegalDocumentType {
    PRIVACY_NOTICE,
    TERMS_AND_CONDITIONS,
    WORKPLACE_TRACKING_NOTICE,
}

enum class ConsentPurpose {
    PROXIMITY_ALERTS,
    OPTIONAL_ANALYTICS,
    DRIVER_PUBLIC_CONTACT,
    LIVE_MAP_SHARING,
}

enum class ConsentAction {
    GRANTED,
    WITHDRAWN,
    EXPIRED,
}

data class LegalDocumentVersion(
    val id: Long,
    val docType: LegalDocumentType,
    val language: String,
    val version: String,
    val contentSha256: String,
    val contentText: String,
    val effectiveAt: Instant,
)

data class ConsentRecord(
    val id: Long,
    val userId: Long,
    val purpose: ConsentPurpose,
    val action: ConsentAction,
    val legalDocumentVersionId: Long,
    val uiSurface: String,
    val method: String,
    val occurredAt: Instant,
    val expiresAt: Instant?,
)

data class CurrentConsentState(
    val purpose: ConsentPurpose,
    val granted: Boolean,
    val legalDocumentVersionId: Long,
    val updatedAt: Instant,
    val expiresAt: Instant?,
)

data class RecordConsentCommand(
    val userId: Long,
    val purpose: ConsentPurpose,
    val legalDocumentVersionId: Long,
    val uiSurface: String,
    val method: String,
    val expiresAt: Instant?,
)

data class UserPolicyAcknowledgement(
    val id: Long,
    val userId: Long,
    val companyId: Long,
    val actorCapacity: String,
    val legalDocumentVersionId: Long,
    val noticeSha256: String,
    val acknowledgedAt: Instant,
)

data class TrackingNoticeStatus(
    val companyId: Long,
    val documentVersion: LegalDocumentVersion?,
    val acknowledged: Boolean,
    val acknowledgedAt: Instant?,
)

data class AcknowledgeTrackingNoticeCommand(
    val userId: Long,
    val companyId: Long,
    val legalDocumentVersionId: Long,
    val actorCapacity: String,
)

data class AppendConsentRecord(
    val userId: Long,
    val purpose: ConsentPurpose,
    val action: ConsentAction,
    val legalDocumentVersionId: Long,
    val uiSurface: String,
    val method: String,
    val occurredAt: Instant,
    val expiresAt: Instant?,
)

data class InsertPolicyAcknowledgement(
    val userId: Long,
    val companyId: Long,
    val actorCapacity: String,
    val legalDocumentVersionId: Long,
    val noticeSha256: String,
    val acknowledgedAt: Instant,
)

enum class ComplianceError {
    DOCUMENT_VERSION_NOT_FOUND,
    INVALID_PURPOSE,
    INVALID_CONSENT_REQUEST,
    NOT_A_MEMBER,
    INVALID_DOCUMENT_TYPE,
    INVALID_ACTOR_CAPACITY,
}
