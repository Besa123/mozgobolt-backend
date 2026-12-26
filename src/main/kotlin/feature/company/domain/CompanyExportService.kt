/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.company.domain.model.CompanyDataExport
import com.mozgobolt.feature.company.domain.model.CompanyError

/** Service for EU Data Act Chapter VI (Arts. 23–31) zero-fee B2B SaaS company exports. */
interface CompanyExportService {
    /**
     * Exports machine-readable company, fleet, membership, and shift summary data for [companyId]
     * when [adminUserId] holds administrative membership in that company.
     */
    suspend fun exportCompanyData(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<CompanyDataExport, CompanyError>
}
