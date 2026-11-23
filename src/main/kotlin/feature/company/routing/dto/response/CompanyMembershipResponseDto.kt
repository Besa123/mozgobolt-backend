/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.routing.dto.response

import com.mozgobolt.feature.company.domain.model.CompanyMemberSummary
import kotlinx.serialization.Serializable

@Serializable
data class CompanyMembershipResponseDto(
    val userId: Long,
    val name: String,
    val role: String,
    val hasActiveShiftInCompany: Boolean? = null,
)

fun CompanyMemberSummary.toResponseDto() =
    CompanyMembershipResponseDto(
        userId = userId,
        name = name,
        role = role.name,
        hasActiveShiftInCompany = hasActiveShiftInCompany,
    )
