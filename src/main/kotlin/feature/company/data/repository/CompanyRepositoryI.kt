/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.data.repository

import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.feature.company.data.database.CompaniesTable
import com.mozgobolt.feature.company.data.database.CompanyMembershipsTable
import com.mozgobolt.feature.company.data.mapper.toCompany
import com.mozgobolt.feature.company.domain.CompanyInviteLookup
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.company.domain.model.Company
import com.mozgobolt.feature.company.domain.model.CompanyUpdateFields
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.updateReturning
import java.time.Instant

class CompanyRepositoryI : CompanyRepository {
    override suspend fun create(
        name: String,
        inviteCode: String,
    ): Company {
        val createdAt = Instant.now()
        val id =
            CompaniesTable.insertAndGetId {
                it[CompaniesTable.name] = name
                it[CompaniesTable.inviteCode] = inviteCode
                it[CompaniesTable.createdAt] = createdAt
            }
        return Company(
            id = id.value,
            name = name,
            inviteCode = inviteCode,
            createdAt = createdAt,
            version = 1L,
        )
    }

    override suspend fun findByInviteCode(inviteCode: String): Company? =
        CompaniesTable
            .select(COMPANY_COLUMNS)
            .where { CompaniesTable.inviteCode eq inviteCode }
            .singleOrNull()
            ?.toCompany()

    override suspend fun findById(companyId: Long): Company? =
        CompaniesTable
            .select(COMPANY_COLUMNS)
            .where { CompaniesTable.id eq companyId }
            .singleOrNull()
            ?.toCompany()

    override suspend fun findInviteCodeWithMemberRole(
        companyId: Long,
        userId: Long,
    ): CompanyInviteLookup =
        CompaniesTable
            .join(
                otherTable = CompanyMembershipsTable,
                joinType = JoinType.LEFT,
                onColumn = CompaniesTable.id,
                otherColumn = CompanyMembershipsTable.companyId,
                additionalConstraint = { CompanyMembershipsTable.userId eq userId },
            ).select(CompaniesTable.inviteCode, CompanyMembershipsTable.role)
            .where { CompaniesTable.id eq companyId }
            .singleOrNull()
            ?.let { row ->
                CompanyInviteLookup.Found(
                    inviteCode = row[CompaniesTable.inviteCode],
                    callerRole = row.getOrNull(CompanyMembershipsTable.role),
                )
            } ?: CompanyInviteLookup.CompanyNotFound

    override suspend fun findByIdForUpdate(companyId: Long): Company? =
        CompaniesTable
            .select(COMPANY_COLUMNS)
            .where { CompaniesTable.id eq companyId }
            .forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())
            .singleOrNull()
            ?.toCompany()

    override suspend fun findByIdForDelete(companyId: Long): Company? =
        CompaniesTable
            .select(COMPANY_COLUMNS)
            .where { CompaniesTable.id eq companyId }
            .forUpdate(ForUpdateOption.PostgreSQL.ForUpdate())
            .singleOrNull()
            ?.toCompany()

    override suspend fun rename(
        companyId: Long,
        newName: String,
        expectedVersion: Long,
    ): Company? =
        CompaniesTable
            .updateReturning(
                returning = COMPANY_COLUMNS,
                where = { (CompaniesTable.id eq companyId) and (CompaniesTable.version eq expectedVersion) },
            ) {
                it[name] = newName
                it[version] = expectedVersion + 1L
            }.singleOrNull()
            ?.toCompany()

    override suspend fun updateCompany(
        companyId: Long,
        fields: CompanyUpdateFields,
        expectedVersion: Long,
    ): Company? =
        CompaniesTable
            .updateReturning(
                returning = COMPANY_COLUMNS,
                where = { (CompaniesTable.id eq companyId) and (CompaniesTable.version eq expectedVersion) },
            ) {
                it[name] = fields.name
                it[legalName] = fields.legalName
                it[registeredSeat] = fields.registeredSeat
                it[taxNumber] = fields.taxNumber
                it[registrationNumber] = fields.registrationNumber
                it[commercialRegisterNumber] = fields.commercialRegisterNumber
                it[mozgoboltNoticeAttestedAt] = fields.mozgoboltNoticeAttestedAt
                it[version] = expectedVersion + 1L
            }.singleOrNull()
            ?.toCompany()

    override suspend fun updateInviteCode(
        companyId: Long,
        newInviteCode: String,
    ): Company? =
        CompaniesTable
            .updateReturning(
                returning = COMPANY_COLUMNS,
                where = { CompaniesTable.id eq companyId },
            ) {
                it[inviteCode] = newInviteCode
                it[version] = CompaniesTable.version + 1L
            }.singleOrNull()
            ?.toCompany()

    override suspend fun incrementVersion(companyId: Long) {
        CompaniesTable.update(where = { CompaniesTable.id eq companyId }) {
            it[version] = CompaniesTable.version + 1L
        }
    }

    override suspend fun delete(companyId: Long): Boolean =
        CompaniesTable.deleteWhere { CompaniesTable.id eq companyId } > 0

    override suspend fun currentDatabaseTime(): Instant = PostgresDatabaseClock.now()

    private companion object {
        private val COMPANY_COLUMNS =
            listOf(
                CompaniesTable.id,
                CompaniesTable.name,
                CompaniesTable.inviteCode,
                CompaniesTable.createdAt,
                CompaniesTable.version,
                CompaniesTable.legalName,
                CompaniesTable.registeredSeat,
                CompaniesTable.taxNumber,
                CompaniesTable.registrationNumber,
                CompaniesTable.commercialRegisterNumber,
                CompaniesTable.mozgoboltNoticeAttestedAt,
            )
    }
}
