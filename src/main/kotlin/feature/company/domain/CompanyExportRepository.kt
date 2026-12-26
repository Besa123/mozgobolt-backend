/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.domain

import com.mozgobolt.feature.company.domain.model.CompanyDataExportSnapshot

/** Persistence reader for company-scoped EU Data Act Chapter VI B2B portability exports. */
interface CompanyExportRepository {
    /**
     * Loads a snapshot of non-secret company metadata, fleet vehicles, membership descriptors,
     * and shift summaries for [companyId], or `null` if the company does not exist.
     */
    suspend fun findCompanyExportSnapshot(companyId: Long): CompanyDataExportSnapshot?
}
