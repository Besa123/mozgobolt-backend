/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.di

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.UserRestrictionChecker
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.proximityNotification.data.repository.ProximityAlertCandidateRepositoryI
import com.mozgobolt.feature.proximityNotification.data.repository.ProximityNotificationRepositoryI
import com.mozgobolt.feature.proximityNotification.domain.ProximityAlertCandidateRepository
import com.mozgobolt.feature.proximityNotification.domain.ProximityAlertService
import com.mozgobolt.feature.proximityNotification.domain.ProximityNotificationRepository
import com.mozgobolt.feature.proximityNotification.service.AsyncProximityAlertDispatcher
import com.mozgobolt.feature.proximityNotification.service.ProximityAlertServiceI
import com.mozgobolt.feature.proximityNotification.service.ProximityNotificationRetentionPurger
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingMetrics
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.provide
import io.ktor.server.plugins.di.resolve
import io.ktor.util.AttributeKey
import kotlin.time.Duration.Companion.days

internal val ASYNC_PROXIMITY_ALERT_DISPATCHER_ATTRIBUTE =
    AttributeKey<AsyncProximityAlertDispatcher>("async-proximity-alert-dispatcher")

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
                legalHoldChecker = resolve<LegalHoldChecker>(),
            )
        }
        provide<AsyncProximityAlertDispatcher> {
            val metrics = resolve<VehicleTrackingMetrics>()
            val delegate =
                ProximityAlertServiceI(
                    candidateRepository = resolve<ProximityAlertCandidateRepository>(),
                    proximityNotificationRepository = resolve<ProximityNotificationRepository>(),
                    deviceInstallationService = resolve<DeviceInstallationService>(),
                    tx = resolve<TransactionalRunner>(),
                    metrics = metrics,
                    userRestrictionChecker = resolve<UserRestrictionChecker>(),
                )
            AsyncProximityAlertDispatcher(
                delegate = delegate,
                backgroundScope = resolve<ApplicationBackgroundScope>(),
                metrics = metrics,
            ).also { dispatcher ->
                this@configureProximityNotificationDependencyInjection.attributes.put(
                    ASYNC_PROXIMITY_ALERT_DISPATCHER_ATTRIBUTE,
                    dispatcher,
                )
            }
        }
        provide<ProximityAlertService> { resolve<AsyncProximityAlertDispatcher>() }
    }
}

fun Application.configureAsyncProximityAlertDispatcher() {
    val dispatcher: AsyncProximityAlertDispatcher by dependencies
    attributes.put(ASYNC_PROXIMITY_ALERT_DISPATCHER_ATTRIBUTE, dispatcher)
    dispatcher.start()
}

fun Application.configureProximityNotificationRetentionPurger() {
    val purger: ProximityNotificationRetentionPurger by dependencies
    purger.start()
}
