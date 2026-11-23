/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.companyFavorite.data.mapper

import com.mozgobolt.feature.companyFavorite.data.database.CompanyFavoritesTable
import com.mozgobolt.feature.companyFavorite.domain.model.CompanyFavorite
import org.jetbrains.exposed.v1.core.ResultRow

fun ResultRow.toCompanyFavorite() =
    CompanyFavorite(
        userId = this[CompanyFavoritesTable.userId],
        companyId = this[CompanyFavoritesTable.companyId],
        createdAt = this[CompanyFavoritesTable.createdAt],
    )
