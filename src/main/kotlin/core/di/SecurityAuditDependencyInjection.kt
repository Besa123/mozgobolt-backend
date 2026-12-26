/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.di

import com.mozgobolt.core.data.audit.PostgresSecurityAuditLogPartitionManager
import com.mozgobolt.core.data.audit.SecurityAuditLogRetentionPurger
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.audit.SecurityAuditLogPartitionManager
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.RuntimeExecutionDispatchers
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.provide
import io.ktor.server.plugins.di.resolve
import kotlin.time.Duration.Companion.days

internal fun Application.configureSecurityAuditDependencyInjection(appConfig: AppConfig) {
    dependencies {
        provide<SecurityAuditLogPartitionManager> {
            PostgresSecurityAuditLogPartitionManager(
                dataSource = resolve<MaintenanceDataSource>().dataSource,
                ioDispatcher = resolve<RuntimeExecutionDispatchers>().databaseMaintenance,
            )
        }
        provide<SecurityAuditLogRetentionPurger> {
            SecurityAuditLogRetentionPurger(
                partitionManager = resolve<SecurityAuditLogPartitionManager>(),
                tx = resolve<TransactionalRunner>(),
                backgroundScope = resolve<ApplicationBackgroundScope>(),
                retentionPeriod = appConfig.retention.securityAuditLogRetentionDays.days,
                legalHoldChecker = resolve<LegalHoldChecker>(),
            )
        }
    }
}

fun Application.configureSecurityAuditLogRetentionPurger() {
    val purger: SecurityAuditLogRetentionPurger by dependencies
    purger.start()
}
