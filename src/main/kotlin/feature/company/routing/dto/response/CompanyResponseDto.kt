/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.routing.dto.response

import com.mozgobolt.feature.company.domain.model.Company
import kotlinx.serialization.Serializable

@Serializable
data class CompanyResponseDto(
    val id: Long,
    val name: String,
    val inviteCode: String? = null,
)

@Serializable
data class InviteCodeResponseDto(
    val inviteCode: String,
)

fun Company.toResponseDto() =
    CompanyResponseDto(
        id = id,
        name = name,
        inviteCode = inviteCode,
    )

fun Company.toMemberResponseDto() =
    CompanyResponseDto(
        id = id,
        name = name,
    )
