/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.di

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.compliance.data.repository.ComplianceRepositoryI
import com.mozgobolt.feature.compliance.data.repository.LegalHoldRepositoryI
import com.mozgobolt.feature.compliance.data.repository.PrivacyExportRepositoryI
import com.mozgobolt.feature.compliance.domain.ComplianceRepository
import com.mozgobolt.feature.compliance.domain.ComplianceService
import com.mozgobolt.feature.compliance.domain.ErasureTombstoneRecorder
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.PrivacyExportRepository
import com.mozgobolt.feature.compliance.domain.PrivacyRightsService
import com.mozgobolt.feature.compliance.service.ComplianceServiceI
import com.mozgobolt.feature.compliance.service.PrivacyRightsServiceI
import com.mozgobolt.feature.compliance.service.toPrivacyExportMetadataConfig
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.user.domain.UserPrivacyRestrictionRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.provide
import io.ktor.server.plugins.di.resolve
import java.time.Clock

fun Application.configureComplianceDependencyInjection() {
    dependencies {
        provide<ComplianceRepository> { ComplianceRepositoryI() }
        provide<LegalHoldRepositoryI> {
            LegalHoldRepositoryI(
                tokenManager = resolve<TokenManager>(),
                tx = resolve<TransactionalRunner>(),
            )
        }
        provide<LegalHoldChecker> { resolve<LegalHoldRepositoryI>() }
        provide<ErasureTombstoneRecorder> { resolve<LegalHoldRepositoryI>() }
        provide<ComplianceService> {
            ComplianceServiceI(
                complianceRepository = resolve<ComplianceRepository>(),
                tx = resolve<TransactionalRunner>(),
                clock = Clock.systemUTC(),
                companyMembershipRepository = resolve<CompanyMembershipRepository>(),
            )
        }
        provide<PrivacyExportRepository> { PrivacyExportRepositoryI() }
        provide<PrivacyRightsService> {
            PrivacyRightsServiceI(
                privacyExportRepository = resolve<PrivacyExportRepository>(),
                userPrivacyRestrictionRepository = resolve<UserPrivacyRestrictionRepository>(),
                tx = resolve<TransactionalRunner>(),
                clock = Clock.systemUTC(),
                metadataConfig = resolve<AppConfig>().toPrivacyExportMetadataConfig(),
                vehicleAssignmentQueryRepository = resolve<VehicleAssignmentRepository>(),
                vehicleLocationHub = resolve<VehicleLocationHub>(),
                syncService = resolve<SyncService>(),
            )
        }
    }
}
