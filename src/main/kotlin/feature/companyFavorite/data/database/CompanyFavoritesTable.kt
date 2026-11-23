/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.companyFavorite.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.company.data.database.CompaniesTable
import com.mozgobolt.feature.user.data.database.UsersTable
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

data object CompanyFavoritesTable : Table("company_favorites") {
    val userId =
        long("user_id").references(
            UsersTable.id,
            onDelete = ReferenceOption.CASCADE,
            onUpdate = ReferenceOption.RESTRICT,
        )
    val companyId =
        long("company_id")
            .references(
                CompaniesTable.id,
                onDelete = ReferenceOption.CASCADE,
                onUpdate = ReferenceOption.RESTRICT,
            ).index()
    val createdAt = timestamptz("created_at")
    override val primaryKey = PrimaryKey(userId, companyId, name = "pk_company_favorites")
}
