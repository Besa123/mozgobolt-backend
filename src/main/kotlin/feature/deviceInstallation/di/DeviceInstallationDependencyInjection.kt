/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.di

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.push.PushNotificationSender
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.appEnvironment
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.deviceInstallation.data.repository.DeviceInstallationRepositoryI
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationRepository
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.deviceInstallation.service.DeviceInstallationRetentionPurger
import com.mozgobolt.feature.deviceInstallation.service.DeviceInstallationServiceI
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.provide
import io.ktor.server.plugins.di.resolve
import kotlin.time.Duration.Companion.days

fun Application.configureDeviceInstallationDependencyInjection() {
    val appEnv = appEnvironment()
    dependencies {
        provide<DeviceInstallationRepository> {
            val security = resolve<AppConfig>().security
            val configured = security.tokenHmacKey.takeIf(String::isNotBlank)
            val installationHashKey =
                when {
                    configured != null -> {
                        configured
                    }

                    appEnv.isProductionHardened -> {
                        error("TOKEN_HMAC_KEY must be configured in production")
                    }

                    else -> {
                        "non-prod-device-installation-v1:${security.passwordPepper}"
                    }
                }
            DeviceInstallationRepositoryI(installationHashKey = installationHashKey)
        }
        provide<DeviceInstallationService> {
            DeviceInstallationServiceI(
                deviceInstallationRepository = resolve<DeviceInstallationRepository>(),
                tx = resolve<TransactionalRunner>(),
                pushNotificationSender = resolve<PushNotificationSender>(),
            )
        }
        provide<DeviceInstallationRetentionPurger> {
            DeviceInstallationRetentionPurger(
                repository = resolve<DeviceInstallationRepository>(),
                tx = resolve<TransactionalRunner>(),
                backgroundScope = resolve<ApplicationBackgroundScope>(),
                retentionPeriod = resolve<AppConfig>().retention.deviceInstallationIdleDays.days,
                legalHoldChecker = resolve<LegalHoldChecker>(),
            )
        }
    }
}

fun Application.configureDeviceInstallationRetentionPurger() {
    val purger: DeviceInstallationRetentionPurger by dependencies
    purger.start()
}
