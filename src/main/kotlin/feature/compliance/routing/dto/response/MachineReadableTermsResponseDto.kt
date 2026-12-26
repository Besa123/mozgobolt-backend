/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing.dto.response

import com.mozgobolt.feature.compliance.domain.model.LegalDocumentVersion
import kotlinx.serialization.Serializable

/** Machine-readable terms and content-moderation metadata (`DSA Art. 14`). */
@Serializable
data class MachineReadableTermsResponseDto(
    val schemaVersion: String,
    val serviceName: String,
    val acceptedLanguages: List<String>,
    val moderationPolicies: ModerationPolicySummaryDto,
    val algorithmicTransparency: AlgorithmicTransparencyDto,
    val humanReview: HumanReviewSummaryDto,
    val internalComplaintHandling: ComplaintHandlingSummaryDto,
    val currentDocuments: List<LegalDocumentSummaryDto>,
)

@Serializable
data class ModerationPolicySummaryDto(
    val prohibitedContentCategories: List<String>,
    val restrictionMeasures: List<String>,
    val isNoticeAndActionSupported: Boolean,
    val isStatementOfReasonsProvided: Boolean,
)

@Serializable
data class AlgorithmicTransparencyDto(
    val hasAutomatedModeration: Boolean,
    val hasAlgorithmicAdProfiling: Boolean,
    val recommenderParameters: List<String>,
    val isNonProfilingModeAvailable: Boolean,
)

@Serializable
data class HumanReviewSummaryDto(
    val isHumanReviewAvailable: Boolean,
    val humanReviewTrigger: String,
    val contactEmail: String,
    val contactUrl: String,
)

@Serializable
data class ComplaintHandlingSummaryDto(
    val isAvailable: Boolean,
    val responseSlaDays: Int,
    val retentionYears: Int,
    val complaintEmail: String,
    val complaintUrl: String,
)

@Serializable
data class LegalDocumentSummaryDto(
    val id: Long,
    val docType: String,
    val language: String,
    val version: String,
    val contentSha256: String,
    val effectiveAt: String,
)

fun LegalDocumentVersion.toSummaryDto(): LegalDocumentSummaryDto =
    LegalDocumentSummaryDto(
        id = id,
        docType = docType.name,
        language = language,
        version = version,
        contentSha256 = contentSha256,
        effectiveAt = effectiveAt.toString(),
    )
