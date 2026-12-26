/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing.dto.response

import com.mozgobolt.feature.compliance.domain.model.ConsentRecord
import kotlinx.serialization.Serializable

@Serializable
data class ConsentRecordResponseDto(
    val id: Long,
    val purpose: String,
    val action: String,
    val legalDocumentVersionId: Long,
    val uiSurface: String,
    val method: String,
    val occurredAt: String,
    val expiresAt: String?,
)

fun ConsentRecord.toResponseDto(): ConsentRecordResponseDto =
    ConsentRecordResponseDto(
        id = id,
        purpose = purpose.name,
        action = action.name,
        legalDocumentVersionId = legalDocumentVersionId,
        uiSurface = uiSurface,
        method = method,
        occurredAt = occurredAt.toString(),
        expiresAt = expiresAt?.toString(),
    )
