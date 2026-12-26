/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.domain

import com.mozgobolt.feature.company.domain.model.Company
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.domain.model.CompanyUpdateFields
import java.time.Instant

/** Result of reading a company's invite code together with a caller's membership role in one snapshot. */
sealed interface CompanyInviteLookup {
    /** No company exists with the requested ID. */
    data object CompanyNotFound : CompanyInviteLookup

    /** Company exists with [inviteCode], and [callerRole] is `null` when the caller is not a member. */
    data class Found(
        val inviteCode: String,
        val callerRole: CompanyRole?,
    ) : CompanyInviteLookup
}

/** Persistence operations for company records and invite codes. */
interface CompanyRepository {
    /** Creates a company with the supplied name and invite code. */
    suspend fun create(
        name: String,
        inviteCode: String,
    ): Company

    /** Finds the company associated with an invite code. */
    suspend fun findByInviteCode(inviteCode: String): Company?

    /** Finds a company by its identifier. */
    suspend fun findById(companyId: Long): Company?

    /** Reads a company's invite code and [userId]'s membership role in one statement snapshot. */
    suspend fun findInviteCodeWithMemberRole(
        companyId: Long,
        userId: Long,
    ): CompanyInviteLookup = error("findInviteCodeWithMemberRole not implemented")

    /**
     * Reads and locks the company row (`FOR NO KEY UPDATE`) for the remainder of the caller's transaction.
     * Membership mutations use this stable row to serialize company-wide invariants.
     */
    suspend fun findByIdForUpdate(companyId: Long): Company?

    /** Reads and locks the company row (`FOR UPDATE`) for company deletion. */
    suspend fun findByIdForDelete(companyId: Long): Company? = findByIdForUpdate(companyId)

    /** Replaces a company's name when its version matches [expectedVersion], returning the updated record. */
    suspend fun rename(
        companyId: Long,
        newName: String,
        expectedVersion: Long,
    ): Company?

    /**
     * Replaces a company's mutable display name and statutory 210/2009. Korm. r. fields when its
     * version matches [expectedVersion], returning the updated record.
     */
    suspend fun updateCompany(
        companyId: Long,
        fields: CompanyUpdateFields,
        expectedVersion: Long,
    ): Company? = error("updateCompany not implemented")

    /** Replaces a company's invite code and returns the updated record, if it exists. */
    suspend fun updateInviteCode(
        companyId: Long,
        newInviteCode: String,
    ): Company?

    /** Atomically increments a company's version counter. */
    suspend fun incrementVersion(companyId: Long)

    /** Deletes a company and reports whether a row was removed. */
    suspend fun delete(companyId: Long): Boolean

    /** Returns the authoritative database time inside the caller's active transaction. */
    suspend fun currentDatabaseTime(): Instant = Instant.now()
}
