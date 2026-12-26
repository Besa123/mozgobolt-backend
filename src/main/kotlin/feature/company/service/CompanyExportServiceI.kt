/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.company.domain.CompanyExportRepository
import com.mozgobolt.feature.company.domain.CompanyExportService
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.model.CompanyDataExport
import com.mozgobolt.feature.company.domain.model.CompanyDataExportSnapshot
import com.mozgobolt.feature.company.domain.model.CompanyError
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.domain.model.EU_DATA_ACT_PORTABILITY_NOTICE
import java.time.Clock
import java.time.Instant

class CompanyExportServiceI(
    private val companyExportRepository: CompanyExportRepository,
    private val membershipRepository: CompanyMembershipRepository,
    private val tx: TransactionalRunner,
    private val clock: Clock = Clock.systemUTC(),
) : CompanyExportService {
    override suspend fun exportCompanyData(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<CompanyDataExport, CompanyError> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            val membership =
                membershipRepository.find(companyId, adminUserId)
                    ?: return@transactional AppResult.Error(CompanyError.COMPANY_NOT_FOUND)
            if (membership.role != CompanyRole.ADMIN) {
                return@transactional AppResult.Error(CompanyError.NOT_COMPANY_ADMIN)
            }
            val snapshot =
                companyExportRepository.findCompanyExportSnapshot(companyId)
                    ?: return@transactional AppResult.Error(CompanyError.COMPANY_NOT_FOUND)
            AppResult.Success(buildCompanyDataExport(snapshot = snapshot, exportedAt = clock.instant()))
        }
}

private fun buildCompanyDataExport(
    snapshot: CompanyDataExportSnapshot,
    exportedAt: Instant,
): CompanyDataExport =
    CompanyDataExport(
        exportedAt = exportedAt,
        dataActNotice = EU_DATA_ACT_PORTABILITY_NOTICE,
        company = snapshot.company,
        vehicles = snapshot.vehicles,
        memberships = snapshot.memberships,
        shiftSummaries = snapshot.shiftSummaries,
    )
