/*
 * SPDX-License-Identifier: Apache-2.0
 */

@file:Suppress("UnusedImports")

package com.mozgobolt

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.RuntimeExecutionDispatchers
import com.mozgobolt.core.modules.allowedPictureHosts
import com.mozgobolt.core.modules.hosts
import com.mozgobolt.core.modules.plugin.SSE_CONNECTION_LEASE_STORE_ATTRIBUTE
import com.mozgobolt.core.modules.plugin.SseConnectionLimiter
import com.mozgobolt.core.modules.plugin.installGlobalRequestBodyLimit
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.feature.company.domain.CompanyService
import com.mozgobolt.feature.company.routing.companyRoutes
import com.mozgobolt.feature.companyFavorite.domain.CompanyFavoriteService
import com.mozgobolt.feature.companyFavorite.routing.companyFavoriteRoutes
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.deviceInstallation.routing.deviceInstallationRoutes
import com.mozgobolt.feature.health.routing.infrastructureRoutes
import com.mozgobolt.feature.savedLocation.domain.SavedLocationService
import com.mozgobolt.feature.savedLocation.routing.savedLocationRoutes
import com.mozgobolt.feature.sync.domain.PubNubSyncService
import com.mozgobolt.feature.sync.domain.SyncEventHub
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.routing.syncRoutes
import com.mozgobolt.feature.user.domain.PreparedAccountOperations
import com.mozgobolt.feature.user.domain.UserService
import com.mozgobolt.feature.user.domain.UserSessionService
import com.mozgobolt.feature.user.routing.authRoutes
import com.mozgobolt.feature.vehicle.domain.VehicleService
import com.mozgobolt.feature.vehicle.routing.VehicleRouteDependencies
import com.mozgobolt.feature.vehicle.routing.vehicleRoutes
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.routing.vehicleAssignmentRoutes
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingHub
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingService
import com.mozgobolt.feature.vehiclePing.routing.vehiclePingRoutes
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingService
import com.mozgobolt.feature.vehicleTracking.routing.vehicleTrackingRoutes
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.routing.Route
import io.ktor.server.routing.routing
import java.util.Locale
import javax.sql.DataSource
import kotlin.time.Duration.Companion.minutes

/** Resolves feature services and registers the application's HTTP routes. */
fun Application.configureRouting() {
    val wiring = resolveRouteWiring()
    val sseLimiter =
        SseConnectionLimiter(
            leaseStore = attributes.getOrNull(SSE_CONNECTION_LEASE_STORE_ATTRIBUTE),
        )
    val isUserEmailVerified: suspend (Long) -> Boolean = { userId ->
        wiring.userService.findCurrentUser(userId)?.emailVerified == true
    }

    routing {
        installGlobalRequestBodyLimit()
        infrastructureRoutes(
            dataSource = wiring.dataSource,
            ioDispatcher = wiring.runtimeDispatchers.database,
        )

        apiV1 {
            configureFeatureRoutes(
                wiring = wiring,
                sseLimiter = sseLimiter,
                isUserEmailVerified = isUserEmailVerified,
            )
        }
    }
}

private fun Route.configureFeatureRoutes(
    wiring: RouteWiring,
    sseLimiter: SseConnectionLimiter,
    isUserEmailVerified: suspend (Long) -> Boolean,
) {
    configureAccountAndCatalogRoutes(wiring, isUserEmailVerified)
    configureRealtimeAndFleetRoutes(wiring, sseLimiter, isUserEmailVerified)
}

private fun Route.configureAccountAndCatalogRoutes(
    wiring: RouteWiring,
    isUserEmailVerified: suspend (Long) -> Boolean,
) {
    authRoutes(
        userService = wiring.userService,
        userSessionService = wiring.userSessionService,
        idempotencyStore = wiring.idempotencyStore,
        preparedAccountOperations = wiring.preparedAccountOperations,
        isUserEmailVerified = isUserEmailVerified,
        allowedOriginHosts =
            wiring.appConfig.cors
                .hosts()
                .map { it.lowercase(Locale.ROOT) }
                .toSet(),
        refreshTokenMaxAgeSeconds =
            wiring.appConfig.jwt.refreshTokenExpiration
                .minutes
                .inWholeSeconds,
    )
    companyRoutes(
        companyService = wiring.companyService,
        idempotencyStore = wiring.idempotencyStore,
        paginationCursorCodec = wiring.paginationCursorCodec,
        isUserEmailVerified = isUserEmailVerified,
    )
    companyFavoriteRoutes(
        companyFavoriteService = wiring.companyFavoriteService,
        paginationCursorCodec = wiring.paginationCursorCodec,
        isUserEmailVerified = isUserEmailVerified,
    )
    savedLocationRoutes(
        savedLocationService = wiring.savedLocationService,
        idempotencyStore = wiring.idempotencyStore,
        paginationCursorCodec = wiring.paginationCursorCodec,
        isUserEmailVerified = isUserEmailVerified,
    )
    deviceInstallationRoutes(
        deviceInstallationService = wiring.deviceInstallationService,
        isUserEmailVerified = isUserEmailVerified,
    )
}

private fun Route.configureRealtimeAndFleetRoutes(
    wiring: RouteWiring,
    sseLimiter: SseConnectionLimiter,
    isUserEmailVerified: suspend (Long) -> Boolean,
) {
    syncRoutes(
        syncService = wiring.syncService,
        syncEventHub = wiring.syncEventHub,
        accessTokenSessionValidator = wiring.accessTokenSessionValidator,
        pubNubSyncService = wiring.pubNubSyncService,
        isUserEmailVerified = isUserEmailVerified,
        sseLimiter = sseLimiter,
    )
    vehicleRoutes(
        VehicleRouteDependencies(
            vehicleService = wiring.vehicleService,
            vehicleAssignmentService = wiring.vehicleAssignmentService,
            userService = wiring.userService,
            idempotencyStore = wiring.idempotencyStore,
            isUserEmailVerified = isUserEmailVerified,
            paginationCursorCodec = wiring.paginationCursorCodec,
            allowedPictureHosts = wiring.appConfig.allowedPictureHosts(),
        ),
    )
    vehicleAssignmentRoutes(
        vehicleAssignmentService = wiring.vehicleAssignmentService,
        isUserEmailVerified = isUserEmailVerified,
    )
    vehicleTrackingRoutes(
        vehicleTrackingService = wiring.vehicleTrackingService,
        hub = wiring.vehicleLocationHub,
        accessTokenSessionValidator = wiring.accessTokenSessionValidator,
        idempotencyStore = wiring.idempotencyStore,
        isUserEmailVerified = isUserEmailVerified,
        sseLimiter = sseLimiter,
        liveVehicleAliasCodec = wiring.liveVehicleAliasCodec,
    )
    vehiclePingRoutes(
        vehiclePingService = wiring.vehiclePingService,
        hub = wiring.vehiclePingHub,
        idempotencyStore = wiring.idempotencyStore,
        accessTokenSessionValidator = wiring.accessTokenSessionValidator,
        sseLimiter = sseLimiter,
        isUserEmailVerified = isUserEmailVerified,
    )
}

private data class RouteWiring(
    val appConfig: AppConfig,
    val userService: UserService,
    val userSessionService: UserSessionService,
    val preparedAccountOperations: PreparedAccountOperations,
    val syncService: SyncService,
    val syncEventHub: SyncEventHub,
    val pubNubSyncService: PubNubSyncService,
    val companyService: CompanyService,
    val companyFavoriteService: CompanyFavoriteService,
    val savedLocationService: SavedLocationService,
    val vehicleService: VehicleService,
    val vehicleAssignmentService: VehicleAssignmentService,
    val vehicleLocationHub: VehicleLocationHub,
    val liveVehicleAliasCodec: LiveVehicleAliasCodec,
    val vehicleTrackingService: VehicleTrackingService,
    val vehiclePingService: VehiclePingService,
    val vehiclePingHub: VehiclePingHub,
    val deviceInstallationService: DeviceInstallationService,
    val idempotencyStore: IdempotencyStore,
    val accessTokenSessionValidator: AccessTokenSessionValidator,
    val paginationCursorCodec: PaginationCursorCodec,
    val dataSource: DataSource,
    val runtimeDispatchers: RuntimeExecutionDispatchers,
)

private fun Application.resolveRouteWiring(): RouteWiring {
    val appConfig: AppConfig by dependencies
    val userService: UserService by dependencies
    val userSessionService: UserSessionService by dependencies
    val preparedAccountOperations: PreparedAccountOperations by dependencies
    val syncService: SyncService by dependencies
    val syncEventHub: SyncEventHub by dependencies
    val pubNubSyncService: PubNubSyncService by dependencies
    val companyService: CompanyService by dependencies
    val companyFavoriteService: CompanyFavoriteService by dependencies
    val savedLocationService: SavedLocationService by dependencies
    val vehicleService: VehicleService by dependencies
    val vehicleAssignmentService: VehicleAssignmentService by dependencies
    val vehicleLocationHub: VehicleLocationHub by dependencies
    val liveVehicleAliasCodec: LiveVehicleAliasCodec by dependencies
    val vehicleTrackingService: VehicleTrackingService by dependencies
    val vehiclePingService: VehiclePingService by dependencies
    val vehiclePingHub: VehiclePingHub by dependencies
    val deviceInstallationService: DeviceInstallationService by dependencies
    val idempotencyStore: IdempotencyStore by dependencies
    val accessTokenSessionValidator: AccessTokenSessionValidator by dependencies
    val paginationCursorCodec: PaginationCursorCodec by dependencies
    val dataSource: DataSource by dependencies
    val runtimeDispatchers: RuntimeExecutionDispatchers by dependencies
    return RouteWiring(
        appConfig = appConfig,
        userService = userService,
        userSessionService = userSessionService,
        preparedAccountOperations = preparedAccountOperations,
        syncService = syncService,
        syncEventHub = syncEventHub,
        pubNubSyncService = pubNubSyncService,
        companyService = companyService,
        companyFavoriteService = companyFavoriteService,
        savedLocationService = savedLocationService,
        vehicleService = vehicleService,
        vehicleAssignmentService = vehicleAssignmentService,
        vehicleLocationHub = vehicleLocationHub,
        liveVehicleAliasCodec = liveVehicleAliasCodec,
        vehicleTrackingService = vehicleTrackingService,
        vehiclePingService = vehiclePingService,
        vehiclePingHub = vehiclePingHub,
        deviceInstallationService = deviceInstallationService,
        idempotencyStore = idempotencyStore,
        accessTokenSessionValidator = accessTokenSessionValidator,
        paginationCursorCodec = paginationCursorCodec,
        dataSource = dataSource,
        runtimeDispatchers = runtimeDispatchers,
    )
}
