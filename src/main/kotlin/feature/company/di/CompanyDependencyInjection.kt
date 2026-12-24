/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.di

import com.mozgobolt.core.data.idempotency.deleteIdempotencyKeysForPrincipalInCurrentTransaction
import com.mozgobolt.core.data.idempotency.userPrincipalScope
import com.mozgobolt.core.domain.audit.SecurityAuditLog
import com.mozgobolt.core.domain.media.MediaDeletionOutboxRepository
import com.mozgobolt.feature.company.data.repository.CompanyMembershipRepositoryI
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.company.domain.CompanyService
import com.mozgobolt.feature.company.service.CompanyServiceI
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.provide
import io.ktor.server.plugins.di.resolve

fun Application.configureCompanyDependencyInjection() {
    dependencies {
        provide<CompanyRepository> { CompanyRepositoryI() }
        provide<CompanyMembershipRepository> { CompanyMembershipRepositoryI() }
        provide<CompanyService> {
            CompanyServiceI(
                companyRepository = resolve(),
                membershipRepository = resolve(),
                companyFavoriteRepository = resolve(),
                vehicleRepository = resolve(),
                vehicleAssignmentService = resolve(),
                syncService = resolve(),
                tx = resolve(),
                mediaDeletionOutboxRepository = resolve<MediaDeletionOutboxRepository>(),
                auditLog = resolve<SecurityAuditLog>(),
                idempotencyEraser = { userId ->
                    deleteIdempotencyKeysForPrincipalInCurrentTransaction(userPrincipalScope(userId))
                },
            )
        }
    }
}
