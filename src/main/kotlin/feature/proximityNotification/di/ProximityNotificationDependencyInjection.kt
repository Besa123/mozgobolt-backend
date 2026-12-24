/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.di

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.proximityNotification.data.repository.ProximityAlertCandidateRepositoryI
import com.mozgobolt.feature.proximityNotification.data.repository.ProximityNotificationRepositoryI
import com.mozgobolt.feature.proximityNotification.domain.ProximityAlertCandidateRepository
import com.mozgobolt.feature.proximityNotification.domain.ProximityAlertService
import com.mozgobolt.feature.proximityNotification.domain.ProximityNotificationRepository
import com.mozgobolt.feature.proximityNotification.service.ProximityAlertServiceI
import com.mozgobolt.feature.proximityNotification.service.ProximityNotificationRetentionPurger
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingMetrics
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.provide
import io.ktor.server.plugins.di.resolve
import kotlin.time.Duration.Companion.days

fun Application.configureProximityNotificationDependencyInjection() {
    dependencies {
        provide<ProximityAlertCandidateRepository> { ProximityAlertCandidateRepositoryI() }
        provide<ProximityNotificationRepository> { ProximityNotificationRepositoryI() }
        provide<ProximityNotificationRetentionPurger> {
            ProximityNotificationRetentionPurger(
                repository = resolve<ProximityNotificationRepository>(),
                tx = resolve<TransactionalRunner>(),
                backgroundScope = resolve<ApplicationBackgroundScope>(),
                retentionPeriod =
                    resolve<AppConfig>().retention.proximityNotificationsRetentionDays.days,
            )
        }
        provide<ProximityAlertService> {
            ProximityAlertServiceI(
                candidateRepository = resolve<ProximityAlertCandidateRepository>(),
                proximityNotificationRepository = resolve<ProximityNotificationRepository>(),
                deviceInstallationService = resolve<DeviceInstallationService>(),
                tx = resolve<TransactionalRunner>(),
                metrics = resolve<VehicleTrackingMetrics>(),
            )
        }
    }
}

fun Application.configureProximityNotificationRetentionPurger() {
    val purger: ProximityNotificationRetentionPurger by dependencies
    purger.start()
}
