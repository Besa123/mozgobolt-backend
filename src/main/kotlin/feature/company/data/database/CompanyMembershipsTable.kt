/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.user.data.database.UsersTable
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.dao.LongEntity
import org.jetbrains.exposed.v1.dao.LongEntityClass

// Exposed mappings define the current schema; Flyway migrations evolve the deployed schema.
data object CompanyMembershipsTable : LongIdTable("company_memberships") {
    val companyId =
        long("company_id").references(
            CompaniesTable.id,
            onDelete = ReferenceOption.CASCADE,
            onUpdate = ReferenceOption.RESTRICT,
        )
    val userId =
        long("user_id")
            .references(
                UsersTable.id,
                onDelete = ReferenceOption.CASCADE,
                onUpdate = ReferenceOption.RESTRICT,
            )
    val role = enumerationByName<CompanyRole>("role", CompanyConstraints.ROLE_COLUMN_LENGTH)
    val joinedAt = timestamptz("joined_at")

    init {
        uniqueIndex(companyId, userId)
        index(false, companyId, joinedAt, id)
        index(false, userId, joinedAt, id)
        check("company_memberships_role_check") {
            role inList CompanyRole.entries
        }
    }
}

class CompanyMembershipEntity(
    id: EntityID<Long>,
) : LongEntity(id) {
    var companyId by CompanyMembershipsTable.companyId
    var userId by CompanyMembershipsTable.userId
    var role by CompanyMembershipsTable.role
    var joinedAt by CompanyMembershipsTable.joinedAt

    companion object : LongEntityClass<CompanyMembershipEntity>(CompanyMembershipsTable)
}
