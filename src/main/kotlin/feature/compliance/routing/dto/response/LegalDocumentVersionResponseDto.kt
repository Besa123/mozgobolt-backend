/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing.dto.response

import com.mozgobolt.feature.compliance.domain.model.LegalDocumentVersion
import kotlinx.serialization.Serializable

@Serializable
data class LegalDocumentVersionResponseDto(
    val id: Long,
    val docType: String,
    val language: String,
    val version: String,
    val contentSha256: String,
    val contentText: String,
    val effectiveAt: String,
)

fun LegalDocumentVersion.toResponseDto(): LegalDocumentVersionResponseDto =
    LegalDocumentVersionResponseDto(
        id = id,
        docType = docType.name,
        language = language,
        version = version,
        contentSha256 = contentSha256,
        contentText = contentText,
        effectiveAt = effectiveAt.toString(),
    )
