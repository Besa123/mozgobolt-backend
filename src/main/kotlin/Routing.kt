/*
 * SPDX-License-Identifier: Apache-2.0
 */

@file:Suppress("UnusedImports")

package com.mozgobolt

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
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
import com.mozgobolt.feature.vehicle.routing.vehicleRoutes
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.routing.vehicleAssignmentRoutes
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingHub
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingService
import com.mozgobolt.feature.vehiclePing.routing.vehiclePingRoutes
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingService
import com.mozgobolt.feature.vehicleTracking.routing.vehicleTrackingRoutes
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.routing.routing

/** Resolves feature services and registers the application's HTTP routes. */
fun Application.configureRouting() {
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
    val vehicleTrackingService: VehicleTrackingService by dependencies
    val vehiclePingService: VehiclePingService by dependencies
    val vehiclePingHub: VehiclePingHub by dependencies
    val deviceInstallationService: DeviceInstallationService by dependencies
    val idempotencyStore: IdempotencyStore by dependencies
    val accessTokenSessionValidator: AccessTokenSessionValidator by dependencies
    val paginationCursorCodec: PaginationCursorCodec by dependencies
    val tx: TransactionalRunner by dependencies

    val sseLimiter = SseConnectionLimiter()
    val isUserEmailVerified: suspend (Long) -> Boolean = { userId ->
        userService.findCurrentUser(userId)?.emailVerified == true
    }

    routing {
        installGlobalRequestBodyLimit()
        infrastructureRoutes(tx)

        apiV1 {
            authRoutes(userService, userSessionService, idempotencyStore, preparedAccountOperations)
            syncRoutes(
                syncService = syncService,
                syncEventHub = syncEventHub,
                accessTokenSessionValidator = accessTokenSessionValidator,
                pubNubSyncService = pubNubSyncService,
                sseLimiter = sseLimiter,
            )
            companyRoutes(companyService, idempotencyStore, paginationCursorCodec)
            companyFavoriteRoutes(companyFavoriteService, paginationCursorCodec)
            savedLocationRoutes(savedLocationService, idempotencyStore, paginationCursorCodec)
            vehicleRoutes(
                vehicleService = vehicleService,
                vehicleAssignmentService = vehicleAssignmentService,
                userService = userService,
                idempotencyStore = idempotencyStore,
                isUserEmailVerified = isUserEmailVerified,
                paginationCursorCodec = paginationCursorCodec,
            )
            vehicleAssignmentRoutes(vehicleAssignmentService)
            vehicleTrackingRoutes(
                vehicleTrackingService = vehicleTrackingService,
                hub = vehicleLocationHub,
                accessTokenSessionValidator = accessTokenSessionValidator,
                idempotencyStore = idempotencyStore,
                sseLimiter = sseLimiter,
                isUserEmailVerified = isUserEmailVerified,
            )
            vehiclePingRoutes(
                vehiclePingService = vehiclePingService,
                hub = vehiclePingHub,
                idempotencyStore = idempotencyStore,
                accessTokenSessionValidator = accessTokenSessionValidator,
                sseLimiter = sseLimiter,
                isUserEmailVerified = isUserEmailVerified,
            )
            deviceInstallationRoutes(deviceInstallationService)
        }
    }
}
