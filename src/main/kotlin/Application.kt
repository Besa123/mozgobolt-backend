/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt

import com.mozgobolt.core.database.DatabaseFactory.runFlywayMigration
import com.mozgobolt.core.di.APP_LIFECYCLE_ATTRIBUTE
import com.mozgobolt.core.di.ApplicationLifecycleState
import com.mozgobolt.core.di.configureDatabaseRecoveryHealthCollector
import com.mozgobolt.core.di.configureDependencyInjection
import com.mozgobolt.core.di.configureIdempotencyRetentionPurger
import com.mozgobolt.core.di.configureMediaDeletionOutboxWorker
import com.mozgobolt.core.di.configureMessageRelay
import com.mozgobolt.core.di.configureSecurityAuditLogRetentionPurger
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.configureModules
import com.mozgobolt.feature.deviceInstallation.di.configureDeviceInstallationRetentionPurger
import com.mozgobolt.feature.proximityNotification.di.configureAsyncProximityAlertDispatcher
import com.mozgobolt.feature.proximityNotification.di.configureProximityNotificationRetentionPurger
import com.mozgobolt.feature.sync.di.configureSyncEventListener
import com.mozgobolt.feature.sync.di.configureSyncEventRetentionPurger
import com.mozgobolt.feature.user.di.configureAuthJourneyMetrics
import com.mozgobolt.feature.user.di.configureSessionRevocationRelay
import com.mozgobolt.feature.user.di.configureUserEmailOutboxWorker
import com.mozgobolt.feature.user.di.configureUserSecurityDataRetentionPurger
import com.mozgobolt.feature.vehicleAssignment.di.configureVehicleAssignmentStaleSessionReaper
import com.mozgobolt.feature.vehiclePing.di.configureVehiclePingIdleFlowSweeper
import com.mozgobolt.feature.vehiclePing.di.configureVehiclePingRelay
import com.mozgobolt.feature.vehiclePing.di.configureVehiclePingRetentionPurger
import com.mozgobolt.feature.vehicleTracking.di.configureVehicleLocationHistoryOutboxWorker
import com.mozgobolt.feature.vehicleTracking.di.configureVehicleLocationHubMaintenance
import com.mozgobolt.feature.vehicleTracking.di.configureVehicleLocationRelay
import com.mozgobolt.feature.vehicleTracking.di.configureVehicleLocationRetentionPurger
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import java.util.TimeZone

/** Installs application dependencies, plugins, routes, migrations, and background workers. */
fun Application.rootModule() {
    TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    val lifecycleState = ApplicationLifecycleState()
    attributes.put(APP_LIFECYCLE_ATTRIBUTE, lifecycleState)
    configureDependencyInjection(lifecycleState)

    val appConfig: AppConfig by dependencies
    runFlywayMigration(appConfig.database)

    configureAuthJourneyMetrics()
    configureModules()
    configureRouting()

    configureIdempotencyRetentionPurger()
    configureSecurityAuditLogRetentionPurger()
    configureDatabaseRecoveryHealthCollector()
    configureMediaDeletionOutboxWorker()
    configureUserEmailOutboxWorker()
    configureUserSecurityDataRetentionPurger()
    configureSyncEventListener()
    configureSyncEventRetentionPurger()
    configureDeviceInstallationRetentionPurger()
    configureProximityNotificationRetentionPurger()
    configureAsyncProximityAlertDispatcher()
    configureVehicleAssignmentStaleSessionReaper()
    configureVehicleLocationHistoryOutboxWorker()
    configureVehicleLocationRetentionPurger()
    configureVehiclePingRetentionPurger()

    configureMessageRelay()
    configureSessionRevocationRelay()
    configureVehicleLocationRelay()
    configureVehiclePingRelay()

    configureVehicleLocationHubMaintenance()
    configureVehiclePingIdleFlowSweeper()
    lifecycleState.markStarted()
}
