/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.DEFAULT_MAX_PAGE_SIZE
import com.mozgobolt.core.domain.pagination.JoinedAtIdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.feature.company.domain.model.Company
import com.mozgobolt.feature.company.domain.model.CompanyDetail
import com.mozgobolt.feature.company.domain.model.CompanyError
import com.mozgobolt.feature.company.domain.model.CompanyMemberSummary
import com.mozgobolt.feature.company.domain.model.CompanyMembershipSummary
import com.mozgobolt.feature.company.domain.model.UpdateCompanyCommand

/** Verifies administrative membership in a company before replayable or mutating routes execute. */
interface CompanyAdminAccessChecker {
    /** Verifies that [adminUserId] currently holds administrative membership in [companyId]. */
    suspend fun verifyAdminAccess(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<Unit, CompanyError> = AppResult.Success(Unit)
}

/** Company and membership use cases with authorization enforced by the service layer. */
interface CompanyService : CompanyAdminAccessChecker {
    /** Creates a company and grants its creator administrative membership. */
    suspend fun createCompany(
        creatorUserId: Long,
        name: String,
    ): AppResult<Company, CompanyError>

    /** Reads a company's details and caller role when the caller is a member. */
    suspend fun getCompany(
        userId: Long,
        companyId: Long,
    ): AppResult<CompanyDetail, CompanyError>

    /** Adds a user to the company identified by an invite code. */
    suspend fun joinCompany(
        userId: Long,
        inviteCode: String,
    ): AppResult<Company, CompanyError>

    /** Partially updates a company's display name and statutory 210/2009. Korm. r. metadata. */
    suspend fun updateCompany(command: UpdateCompanyCommand): AppResult<Company, CompanyError>

    /** Deletes a company when the caller has sufficient administrative access. */
    suspend fun deleteCompany(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<Unit, CompanyError>

    /** Replaces the company's invite code with a freshly generated one — the old code stops
     * working immediately, since [joinCompany] resolves a company strictly by exact invite-code
     * match. Use when a code has leaked beyond its intended audience. */
    suspend fun regenerateInviteCode(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<Company, CompanyError>

    /** Reads the current invite code when the caller is an admin of the company. */
    suspend fun getCurrentInviteCode(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<String, CompanyError>

    /** Lists a keyset-paginated slice of a company's members for a permitted caller. */
    suspend fun listMembers(
        userId: Long,
        companyId: Long,
        maxPageSize: Int = DEFAULT_MAX_PAGE_SIZE,
        cursor: JoinedAtIdKeysetCursor? = null,
    ): AppResult<PageResult<CompanyMemberSummary>, CompanyError>

    /** Lists a keyset-paginated slice of companies and membership roles associated with a user. */
    suspend fun listCompaniesForUser(
        userId: Long,
        maxPageSize: Int = DEFAULT_MAX_PAGE_SIZE,
        cursor: JoinedAtIdKeysetCursor? = null,
    ): AppResult<PageResult<CompanyMembershipSummary>, CompanyError>

    /** Promotes a company member when the caller is authorized to manage membership. */
    suspend fun promoteMember(
        adminUserId: Long,
        companyId: Long,
        targetUserId: Long,
    ): AppResult<Unit, CompanyError>

    /** Demotes a company member when the caller is authorized to manage membership. */
    suspend fun demoteMember(
        adminUserId: Long,
        companyId: Long,
        targetUserId: Long,
    ): AppResult<Unit, CompanyError>

    /** Removes a member when the caller is authorized to manage membership. */
    suspend fun removeMember(
        adminUserId: Long,
        companyId: Long,
        targetUserId: Long,
    ): AppResult<Unit, CompanyError>

    /** Removes the caller from the specified company. */
    suspend fun leaveCompany(
        userId: Long,
        companyId: Long,
    ): AppResult<Unit, CompanyError>
}

/** Renames a company when the caller is an admin and [expectedVersion] matches. */
suspend fun CompanyService.renameCompany(
    adminUserId: Long,
    companyId: Long,
    newName: String,
    expectedVersion: Long,
): AppResult<Company, CompanyError> =
    updateCompany(
        UpdateCompanyCommand(
            adminUserId = adminUserId,
            companyId = companyId,
            name = PatchField.Value(newName),
            expectedVersion = expectedVersion,
        ),
    )
