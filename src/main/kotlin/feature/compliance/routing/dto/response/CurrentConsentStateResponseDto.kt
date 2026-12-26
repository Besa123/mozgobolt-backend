/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing.dto.response

import com.mozgobolt.feature.compliance.domain.model.CurrentConsentState
import kotlinx.serialization.Serializable

@Serializable
data class CurrentConsentStateResponseDto(
    val purpose: String,
    val granted: Boolean,
    val legalDocumentVersionId: Long,
    val updatedAt: String,
    val expiresAt: String?,
)

fun CurrentConsentState.toResponseDto(): CurrentConsentStateResponseDto =
    CurrentConsentStateResponseDto(
        purpose = purpose.name,
        granted = granted,
        legalDocumentVersionId = legalDocumentVersionId,
        updatedAt = updatedAt.toString(),
        expiresAt = expiresAt?.toString(),
    )
