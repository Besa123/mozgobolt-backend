/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.di

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.di.MaintenanceDataSource
import com.mozgobolt.core.domain.messaging.MessageRelay
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.AppEnvironment
import com.mozgobolt.core.modules.RuntimeExecutionDispatchers
import com.mozgobolt.core.modules.appEnvironment
import com.mozgobolt.core.modules.metrics.PrometheusMetrics
import com.mozgobolt.core.modules.plugin.exemptFromRequestTimeout
import com.mozgobolt.core.routing.API_V1_PREFIX
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.UserRestrictionChecker
import com.mozgobolt.feature.proximityNotification.domain.ProximityAlertService
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentTelemetryPort
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleShiftPauseService
import com.mozgobolt.feature.vehicleTracking.data.repository.PostgresVehicleLocationPartitionManager
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationHistoryOutboxRepositoryI
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationRepositoryI
import com.mozgobolt.feature.vehicleTracking.domain.CellIndexer
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import com.mozgobolt.feature.vehicleTracking.domain.NoOpVehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationPartitionManager
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingService
import com.mozgobolt.feature.vehicleTracking.routing.VEHICLE_TRACKING_LIVE_PATH
import com.mozgobolt.feature.vehicleTracking.service.H3CellIndexer
import com.mozgobolt.feature.vehicleTracking.service.InMemoryVehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.service.MicrometerVehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.service.PARTITION_RETENTION_GRACE_PERIOD
import com.mozgobolt.feature.vehicleTracking.service.RedisRelayVehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.service.VehicleLocationHistoryOutboxWorker
import com.mozgobolt.feature.vehicleTracking.service.VehicleLocationHubMaintenanceSweeper
import com.mozgobolt.feature.vehicleTracking.service.VehicleLocationRetentionPurger
import com.mozgobolt.feature.vehicleTracking.service.VehicleLocationStateReconciler
import com.mozgobolt.feature.vehicleTracking.service.VehicleTrackingServiceI
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.DependencyRegistry
import io.ktor.server.plugins.di.dependencies
import kotlin.time.Duration.Companion.hours

fun Application.configureVehicleTrackingDependencyInjection() {
    val appEnv = appEnvironment()
    exemptFromRequestTimeout("$API_V1_PREFIX$VEHICLE_TRACKING_LIVE_PATH")
    dependencies {
        registerTrackingCoreDependencies(appEnv)
        registerTrackingWorkerDependencies()
    }
}

private fun DependencyRegistry.registerTrackingCoreDependencies(appEnv: AppEnvironment) {
    // H3Core.newInstance() loads a native library — do this once, here, not per request; a
    // failure here should fail application startup loudly rather than degrade silently.
    provide<CellIndexer> { H3CellIndexer() }

    // Provided under its own concrete type too (not just VehicleLocationHub) so the maintenance
    // worker can sweep stale live locations and assignment fences.
    provide<InMemoryVehicleLocationHub> {
        InMemoryVehicleLocationHub(
            cellIndexer = resolve<CellIndexer>(),
            metrics = resolve<VehicleTrackingMetrics>(),
        )
    }
    provide<VehicleTrackingMetrics> {
        resolve<PrometheusMetrics>()
            .registry
            ?.let(::MicrometerVehicleTrackingMetrics)
            ?: NoOpVehicleTrackingMetrics
    }

    // Provided under its own concrete type too (not just VehicleLocationHub) purely so
    // configureVehicleLocationRelay() below starts its collector; the shared background scope
    // cancels that job when the application stops.
    provide<RedisRelayVehicleLocationHub> {
        RedisRelayVehicleLocationHub(
            delegate = resolve<InMemoryVehicleLocationHub>(),
            relay = resolve<MessageRelay>(),
            backgroundScope = resolve<ApplicationBackgroundScope>(),
            metrics = resolve<VehicleTrackingMetrics>(),
        )
    }
    provide<VehicleLocationHub> { resolve<RedisRelayVehicleLocationHub>() }
    registerLiveVehicleAliasCodec(appEnv)
    provide<VehicleLocationRepository> { VehicleLocationRepositoryI() }
    provide<VehicleLocationHistoryOutboxRepository> { VehicleLocationHistoryOutboxRepositoryI() }
    provide<VehicleTrackingService> {
        VehicleTrackingServiceI(
            vehicleAssignmentService = resolve<VehicleAssignmentService>(),
            vehicleRepository = resolve<VehicleRepository>(),
            cellIndexer = resolve<CellIndexer>(),
            hub = resolve<VehicleLocationHub>(),
            outbox = resolve<VehicleLocationHistoryOutboxRepository>(),
            proximityAlertService = resolve<ProximityAlertService>(),
            tx = resolve<TransactionalRunner>(),
            metrics = resolve<VehicleTrackingMetrics>(),
            wakeHistoryOutbox = resolve<VehicleLocationHistoryOutboxWorker>()::wake,
            locationRepository = resolve<VehicleLocationRepository>(),
            vehicleAssignmentTelemetry = resolve<VehicleAssignmentTelemetryPort>(),
            vehicleShiftPauseService = resolve<VehicleShiftPauseService>(),
            userRestrictionChecker = resolve<UserRestrictionChecker>(),
        )
    }
}

private fun DependencyRegistry.registerTrackingWorkerDependencies() {
    provide<VehicleLocationPartitionManager> {
        PostgresVehicleLocationPartitionManager(
            dataSource = resolve<MaintenanceDataSource>().dataSource,
            ioDispatcher = resolve<RuntimeExecutionDispatchers>().databaseMaintenance,
        )
    }

    provide<VehicleLocationHistoryOutboxWorker> {
        VehicleLocationHistoryOutboxWorker(
            outbox = resolve<VehicleLocationHistoryOutboxRepository>(),
            repository = resolve<VehicleLocationRepository>(),
            tx = resolve<TransactionalRunner>(),
            backgroundScope = resolve<ApplicationBackgroundScope>(),
            metrics = resolve<VehicleTrackingMetrics>(),
            partitionManager = resolve<VehicleLocationPartitionManager>(),
        )
    }

    provide<VehicleLocationRetentionPurger> {
        val retentionPeriod = resolve<AppConfig>().retention.vehicleLocationsRetentionHours.hours
        VehicleLocationRetentionPurger(
            repository = resolve<VehicleLocationRepository>(),
            outbox = resolve<VehicleLocationHistoryOutboxRepository>(),
            tx = resolve<TransactionalRunner>(),
            backgroundScope = resolve<ApplicationBackgroundScope>(),
            retentionPeriod = retentionPeriod,
            partitionManager = resolve<VehicleLocationPartitionManager>(),
            partitionRetentionPeriod = retentionPeriod + PARTITION_RETENTION_GRACE_PERIOD,
            legalHoldChecker = resolve<LegalHoldChecker>(),
        )
    }
    provide<VehicleLocationStateReconciler> {
        VehicleLocationStateReconciler(
            repository = resolve<VehicleLocationRepository>(),
            tx = resolve<TransactionalRunner>(),
            hub = resolve<InMemoryVehicleLocationHub>(),
            backgroundScope = resolve<ApplicationBackgroundScope>(),
        )
    }
}

fun Application.configureVehicleLocationHistoryOutboxWorker() {
    val worker: VehicleLocationHistoryOutboxWorker by dependencies
    worker.start()
}

fun Application.configureVehicleLocationRetentionPurger() {
    val purger: VehicleLocationRetentionPurger by dependencies
    purger.start()
}

fun Application.configureVehicleLocationRelay() {
    val hub: RedisRelayVehicleLocationHub by dependencies
    val stateReconciler: VehicleLocationStateReconciler by dependencies
    hub.start()
    kotlinx.coroutines.runBlocking {
        hub.awaitSubscriptionReady()
        stateReconciler.reconcile()
    }
    stateReconciler.start()
}

fun Application.configureVehicleLocationHubMaintenance() {
    val hub: InMemoryVehicleLocationHub by dependencies
    val backgroundScope: ApplicationBackgroundScope by dependencies
    VehicleLocationHubMaintenanceSweeper(hub, backgroundScope).start()
}

private fun DependencyRegistry.registerLiveVehicleAliasCodec(appEnv: AppEnvironment) {
    provide<LiveVehicleAliasCodec> {
        val security = resolve<AppConfig>().security
        when {
            security.liveVehicleAliasKey.isNotBlank() -> {
                LiveVehicleAliasCodec(security.liveVehicleAliasKey)
            }

            appEnv.isProductionHardened -> {
                error("LIVE_VEHICLE_ALIAS_KEY must be configured in production")
            }

            security.tokenHmacKey.isNotBlank() -> {
                LiveVehicleAliasCodec.fromParentKey(security.tokenHmacKey)
            }

            else -> {
                LiveVehicleAliasCodec.fromParentKey("non-prod-live-vehicle-alias-v1:${security.passwordPepper}")
            }
        }
    }
}
