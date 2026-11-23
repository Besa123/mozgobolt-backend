/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.companyFavorite.routing.dto.response

import com.mozgobolt.feature.companyFavorite.domain.model.CompanyFavorite
import kotlinx.serialization.Serializable

@Serializable
data class CompanyFavoriteResponseDto(
    val companyId: Long,
)

fun CompanyFavorite.toResponseDto() = CompanyFavoriteResponseDto(companyId = companyId)
