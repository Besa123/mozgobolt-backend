/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing.dto.response

import com.mozgobolt.feature.compliance.domain.model.TrackingNoticeStatus
import com.mozgobolt.feature.compliance.domain.model.UserPolicyAcknowledgement
import kotlinx.serialization.Serializable

@Serializable
data class TrackingNoticeStatusResponseDto(
    val companyId: Long,
    val documentVersion: LegalDocumentVersionResponseDto?,
    val acknowledged: Boolean,
    val acknowledgedAt: String?,
)

@Serializable
data class UserPolicyAcknowledgementResponseDto(
    val id: Long,
    val userId: Long,
    val companyId: Long,
    val actorCapacity: String,
    val legalDocumentVersionId: Long,
    val noticeSha256: String,
    val acknowledgedAt: String,
)

fun TrackingNoticeStatus.toResponseDto(): TrackingNoticeStatusResponseDto =
    TrackingNoticeStatusResponseDto(
        companyId = companyId,
        documentVersion = documentVersion?.toResponseDto(),
        acknowledged = acknowledged,
        acknowledgedAt = acknowledgedAt?.toString(),
    )

fun UserPolicyAcknowledgement.toResponseDto(): UserPolicyAcknowledgementResponseDto =
    UserPolicyAcknowledgementResponseDto(
        id = id,
        userId = userId,
        companyId = companyId,
        actorCapacity = actorCapacity,
        legalDocumentVersionId = legalDocumentVersionId,
        noticeSha256 = noticeSha256,
        acknowledgedAt = acknowledgedAt.toString(),
    )
