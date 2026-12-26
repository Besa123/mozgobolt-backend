/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.moderation.routing.dto.response

import com.mozgobolt.feature.moderation.domain.model.ContentReport
import kotlinx.serialization.Serializable

@Serializable
data class ContentReportResponseDto(
    val id: Long,
    val track: String,
    val status: String,
    val submittedAt: String,
    val slaDueAt: String,
)

fun ContentReport.toResponseDto(): ContentReportResponseDto =
    ContentReportResponseDto(
        id = id,
        track = track.name,
        status = status.name,
        submittedAt = submittedAt.toString(),
        slaDueAt = slaDueAt.toString(),
    )
