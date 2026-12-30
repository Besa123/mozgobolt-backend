/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.di.ApplicationLifecycleState
import com.mozgobolt.core.domain.messaging.MessageRelay
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.domain.security.DpopVerifier
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.RuntimeExecutionDispatchers
import com.mozgobolt.core.modules.hosts
import com.mozgobolt.core.modules.plugin.RateLimitBackend
import com.mozgobolt.core.modules.plugin.SseConnectionLeaseStore
import com.mozgobolt.core.modules.plugin.SseConnectionLimiter
import com.mozgobolt.core.modules.plugin.installGlobalRequestBodyLimit
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.feature.company.domain.CompanyExportService
import com.mozgobolt.feature.company.domain.CompanyService
import com.mozgobolt.feature.company.routing.companyRoutes
import com.mozgobolt.feature.companyFavorite.domain.CompanyFavoriteService
import com.mozgobolt.feature.companyFavorite.routing.companyFavoriteRoutes
import com.mozgobolt.feature.compliance.domain.ComplianceService
import com.mozgobolt.feature.compliance.domain.PrivacyRightsService
import com.mozgobolt.feature.compliance.routing.complianceRoutes
import com.mozgobolt.feature.compliance.routing.privacyRightsRoutes
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.deviceInstallation.routing.deviceInstallationRoutes
import com.mozgobolt.feature.health.routing.infrastructureRoutes
import com.mozgobolt.feature.moderation.domain.ModerationService
import com.mozgobolt.feature.moderation.routing.moderationRoutes
import com.mozgobolt.feature.savedLocation.domain.SavedLocationService
import com.mozgobolt.feature.savedLocation.routing.savedLocationRoutes
import com.mozgobolt.feature.sync.domain.PubNubSyncService
import com.mozgobolt.feature.sync.domain.SyncEventHub
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.routing.syncRoutes
import com.mozgobolt.feature.user.domain.PreparedAccountOperations
import com.mozgobolt.feature.user.domain.TotpMfaService
import com.mozgobolt.feature.user.domain.UserService
import com.mozgobolt.feature.user.domain.UserSessionService
import com.mozgobolt.feature.user.routing.authRoutes
import com.mozgobolt.feature.user.routing.mfaRoutes
import com.mozgobolt.feature.vehicle.domain.LiveVehicleQueryService
import com.mozgobolt.feature.vehicle.domain.VehicleService
import com.mozgobolt.feature.vehicle.routing.VehicleRouteDependencies
import com.mozgobolt.feature.vehicle.routing.vehicleRoutes
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleShiftPauseService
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
            leaseStore = wiring.sseConnectionLeaseStore,
        )
    val isUserEmailVerified: suspend (Long) -> Boolean = { userId ->
        wiring.userService.findCurrentUser(userId)?.emailVerified == true
    }

    routing {
        installGlobalRequestBodyLimit()
        infrastructureRoutes(
            dataSource = wiring.dataSource,
            ioDispatcher = wiring.runtimeDispatchers.database,
            lifecycle = wiring.lifecycleState,
            messageRelay = wiring.messageRelay,
            rateLimitBackend = wiring.rateLimitBackend,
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
    configureAccountAndCatalogRoutes(wiring.accountAndCatalog, isUserEmailVerified)
    configureRealtimeAndFleetRoutes(wiring.realtimeAndFleet, sseLimiter, isUserEmailVerified)
}

private fun Route.configureAccountAndCatalogRoutes(
    wiring: AccountAndCatalogWiring,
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
        dpopVerifier = wiring.dpopVerifier,
        isDpopRequired = wiring.appConfig.security.isDpopRequired,
    )
    mfaRoutes(totpMfaService = wiring.totpMfaService)
    companyRoutes(
        companyService = wiring.companyService,
        companyExportService = wiring.companyExportService,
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
    complianceRoutes(
        complianceService = wiring.complianceService,
        legalConfig = wiring.appConfig.legal,
        idempotencyStore = wiring.idempotencyStore,
        isUserEmailVerified = isUserEmailVerified,
    )
    privacyRightsRoutes(
        privacyRightsService = wiring.privacyRightsService,
        idempotencyStore = wiring.idempotencyStore,
    )
    moderationRoutes(
        moderationService = wiring.moderationService,
        idempotencyStore = wiring.idempotencyStore,
    )
}

private fun Route.configureRealtimeAndFleetRoutes(
    wiring: RealtimeAndFleetWiring,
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
            liveVehicleQueryService = wiring.liveVehicleQueryService,
            vehicleAssignmentService = wiring.vehicleAssignmentService,
            userService = wiring.userService,
            idempotencyStore = wiring.idempotencyStore,
            isUserEmailVerified = isUserEmailVerified,
            paginationCursorCodec = wiring.paginationCursorCodec,
            liveVehicleAliasCodec = wiring.liveVehicleAliasCodec,
        ),
    )
    vehicleAssignmentRoutes(
        vehicleAssignmentService = wiring.vehicleAssignmentService,
        isUserEmailVerified = isUserEmailVerified,
        vehicleShiftPauseService = wiring.vehicleShiftPauseService,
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
    val accountAndCatalog: AccountAndCatalogWiring,
    val realtimeAndFleet: RealtimeAndFleetWiring,
    val userService: UserService,
    val dataSource: DataSource,
    val runtimeDispatchers: RuntimeExecutionDispatchers,
    val lifecycleState: ApplicationLifecycleState,
    val messageRelay: MessageRelay,
    val rateLimitBackend: RateLimitBackend,
    val sseConnectionLeaseStore: SseConnectionLeaseStore,
)

private data class AccountAndCatalogWiring(
    val appConfig: AppConfig,
    val userService: UserService,
    val userSessionService: UserSessionService,
    val totpMfaService: TotpMfaService,
    val dpopVerifier: DpopVerifier,
    val preparedAccountOperations: PreparedAccountOperations,
    val companyService: CompanyService,
    val companyExportService: CompanyExportService,
    val companyFavoriteService: CompanyFavoriteService,
    val complianceService: ComplianceService,
    val moderationService: ModerationService,
    val privacyRightsService: PrivacyRightsService,
    val savedLocationService: SavedLocationService,
    val deviceInstallationService: DeviceInstallationService,
    val idempotencyStore: IdempotencyStore,
    val paginationCursorCodec: PaginationCursorCodec,
)

private data class RealtimeAndFleetWiring(
    val userService: UserService,
    val syncService: SyncService,
    val syncEventHub: SyncEventHub,
    val pubNubSyncService: PubNubSyncService,
    val vehicleService: VehicleService,
    val liveVehicleQueryService: LiveVehicleQueryService,
    val vehicleAssignmentService: VehicleAssignmentService,
    val vehicleShiftPauseService: VehicleShiftPauseService,
    val vehicleLocationHub: VehicleLocationHub,
    val liveVehicleAliasCodec: LiveVehicleAliasCodec,
    val vehicleTrackingService: VehicleTrackingService,
    val vehiclePingService: VehiclePingService,
    val vehiclePingHub: VehiclePingHub,
    val idempotencyStore: IdempotencyStore,
    val accessTokenSessionValidator: AccessTokenSessionValidator,
    val paginationCursorCodec: PaginationCursorCodec,
)

private fun Application.resolveRouteWiring(): RouteWiring {
    val userService: UserService by dependencies
    val idempotencyStore: IdempotencyStore by dependencies
    val paginationCursorCodec: PaginationCursorCodec by dependencies
    val dataSource: DataSource by dependencies
    val runtimeDispatchers: RuntimeExecutionDispatchers by dependencies
    val lifecycleState: ApplicationLifecycleState by dependencies
    val messageRelay: MessageRelay by dependencies
    val rateLimitBackend: RateLimitBackend by dependencies
    val sseConnectionLeaseStore: SseConnectionLeaseStore by dependencies
    return RouteWiring(
        accountAndCatalog = resolveAccountAndCatalogWiring(userService, idempotencyStore, paginationCursorCodec),
        realtimeAndFleet = resolveRealtimeAndFleetWiring(userService, idempotencyStore, paginationCursorCodec),
        userService = userService,
        dataSource = dataSource,
        runtimeDispatchers = runtimeDispatchers,
        lifecycleState = lifecycleState,
        messageRelay = messageRelay,
        rateLimitBackend = rateLimitBackend,
        sseConnectionLeaseStore = sseConnectionLeaseStore,
    )
}

private fun Application.resolveAccountAndCatalogWiring(
    userService: UserService,
    idempotencyStore: IdempotencyStore,
    paginationCursorCodec: PaginationCursorCodec,
): AccountAndCatalogWiring {
    val appConfig: AppConfig by dependencies
    val userSessionService: UserSessionService by dependencies
    val totpMfaService: TotpMfaService by dependencies
    val dpopVerifier: DpopVerifier by dependencies
    val preparedAccountOperations: PreparedAccountOperations by dependencies
    val companyService: CompanyService by dependencies
    val companyExportService: CompanyExportService by dependencies
    val companyFavoriteService: CompanyFavoriteService by dependencies
    val complianceService: ComplianceService by dependencies
    val moderationService: ModerationService by dependencies
    val privacyRightsService: PrivacyRightsService by dependencies
    val savedLocationService: SavedLocationService by dependencies
    val deviceInstallationService: DeviceInstallationService by dependencies
    return AccountAndCatalogWiring(
        appConfig = appConfig,
        userService = userService,
        userSessionService = userSessionService,
        totpMfaService = totpMfaService,
        dpopVerifier = dpopVerifier,
        preparedAccountOperations = preparedAccountOperations,
        companyService = companyService,
        companyExportService = companyExportService,
        companyFavoriteService = companyFavoriteService,
        complianceService = complianceService,
        moderationService = moderationService,
        privacyRightsService = privacyRightsService,
        savedLocationService = savedLocationService,
        deviceInstallationService = deviceInstallationService,
        idempotencyStore = idempotencyStore,
        paginationCursorCodec = paginationCursorCodec,
    )
}

private fun Application.resolveRealtimeAndFleetWiring(
    userService: UserService,
    idempotencyStore: IdempotencyStore,
    paginationCursorCodec: PaginationCursorCodec,
): RealtimeAndFleetWiring {
    val syncService: SyncService by dependencies
    val syncEventHub: SyncEventHub by dependencies
    val pubNubSyncService: PubNubSyncService by dependencies
    val vehicleService: VehicleService by dependencies
    val liveVehicleQueryService: LiveVehicleQueryService by dependencies
    val vehicleAssignmentService: VehicleAssignmentService by dependencies
    val vehicleShiftPauseService: VehicleShiftPauseService by dependencies
    val vehicleLocationHub: VehicleLocationHub by dependencies
    val liveVehicleAliasCodec: LiveVehicleAliasCodec by dependencies
    val vehicleTrackingService: VehicleTrackingService by dependencies
    val vehiclePingService: VehiclePingService by dependencies
    val vehiclePingHub: VehiclePingHub by dependencies
    val accessTokenSessionValidator: AccessTokenSessionValidator by dependencies
    return RealtimeAndFleetWiring(
        userService = userService,
        syncService = syncService,
        syncEventHub = syncEventHub,
        pubNubSyncService = pubNubSyncService,
        vehicleService = vehicleService,
        liveVehicleQueryService = liveVehicleQueryService,
        vehicleAssignmentService = vehicleAssignmentService,
        vehicleShiftPauseService = vehicleShiftPauseService,
        vehicleLocationHub = vehicleLocationHub,
        liveVehicleAliasCodec = liveVehicleAliasCodec,
        vehicleTrackingService = vehicleTrackingService,
        vehiclePingService = vehiclePingService,
        vehiclePingHub = vehiclePingHub,
        idempotencyStore = idempotencyStore,
        accessTokenSessionValidator = accessTokenSessionValidator,
        paginationCursorCodec = paginationCursorCodec,
    )
}
