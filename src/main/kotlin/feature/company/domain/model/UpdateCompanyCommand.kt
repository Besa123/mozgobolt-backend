/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.domain.model

import com.mozgobolt.core.domain.patch.PatchField
import java.time.Instant

/**
 * Partial update command for a company's display name and statutory 210/2009. Korm. r.
 * mozgóbolt identification metadata.
 */
data class UpdateCompanyCommand(
    val adminUserId: Long,
    val companyId: Long,
    val name: PatchField<String> = PatchField.Omitted,
    val legalName: PatchField<String> = PatchField.Omitted,
    val registeredSeat: PatchField<String> = PatchField.Omitted,
    val taxNumber: PatchField<String> = PatchField.Omitted,
    val registrationNumber: PatchField<String> = PatchField.Omitted,
    val commercialRegisterNumber: PatchField<String> = PatchField.Omitted,
    val mozgoboltNoticeAttested: PatchField<Boolean> = PatchField.Omitted,
    val expectedVersion: Long,
)

/** Resolved column values persisted by [com.mozgobolt.feature.company.domain.CompanyRepository.updateCompany]. */
data class CompanyUpdateFields(
    val name: String,
    val legalName: String? = null,
    val registeredSeat: String? = null,
    val taxNumber: String? = null,
    val registrationNumber: String? = null,
    val commercialRegisterNumber: String? = null,
    val mozgoboltNoticeAttestedAt: Instant? = null,
)
