/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehiclePing.routing

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.idempotency.IdempotentResult
import com.mozgobolt.core.data.idempotency.idempotent
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.SSE_EVENT_RECONNECT
import com.mozgobolt.core.modules.plugin.SSE_HEARTBEAT_PERIOD
import com.mozgobolt.core.modules.plugin.SseConnectionLimiter
import com.mozgobolt.core.modules.plugin.defaultSseRetryMillis
import com.mozgobolt.core.modules.plugin.enforceSseConnectionLimit
import com.mozgobolt.core.modules.plugin.runSseCollectionWithReconnectWarning
import com.mozgobolt.core.modules.plugin.sseWithConventions
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.routing.dto.response.idempotentProblem
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.collectWhileAccessSessionActive
import com.mozgobolt.core.utility.functions.currentJwtExpiresAtOrNull
import com.mozgobolt.core.utility.functions.currentTokenFamilyIdOrNull
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.user.routing.buyerOnly
import com.mozgobolt.feature.user.routing.requireVerifiedEmail
import com.mozgobolt.feature.user.routing.vendorOnly
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingHub
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingService
import com.mozgobolt.feature.vehiclePing.domain.model.PingError
import com.mozgobolt.feature.vehiclePing.routing.dto.request.PingVehicleRequestDto
import com.mozgobolt.feature.vehiclePing.routing.dto.response.toResponseDto
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.server.sse.heartbeat
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

const val VEHICLE_PING_LIVE_PATH = "/vehicle-tracking/pings/live"

private const val INVALID_VEHICLE_ID = "INVALID_VEHICLE_ID"
private const val SSE_EVENT_PING = "ping"

fun Route.vehiclePingRoutes(
    vehiclePingService: VehiclePingService,
    hub: VehiclePingHub,
    idempotencyStore: IdempotencyStore,
    accessTokenSessionValidator: AccessTokenSessionValidator,
    isUserEmailVerified: suspend (Long) -> Boolean,
    sseLimiter: SseConnectionLimiter = SseConnectionLimiter(),
) {
    protectedApi {
        buyerOnly {
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before pinging vehicles",
            ) {
                registerVehiclePingRoute(vehiclePingService, idempotencyStore)
            }
        }

        vendorOnly {
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before subscribing to vehicle pings",
            ) {
                vehiclePingLiveRoute(hub, accessTokenSessionValidator, sseLimiter)
            }
        }
    }
}

private fun Route.registerVehiclePingRoute(
    vehiclePingService: VehiclePingService,
    idempotencyStore: IdempotencyStore,
) {
    // A body was added so a buyer can tell the driver roughly where they are — see
    // PingVehicleRequestDto and VehiclePingServiceI for the privacy coarsening applied to it
    // immediately on receipt.
    validatedPost<PingVehicleRequestDto>(
        "/vehicles/{id}/ping",
        BodyLimit.TINY,
        RequestTimeout.STANDARD,
    ) { request ->
        val buyerUserId =
            call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()
        val vehicleId =
            call.parameters["id"]?.toLongOrNull()
                ?: return@validatedPost call.respondProblem(
                    status = HttpStatusCode.BadRequest,
                    code = INVALID_VEHICLE_ID,
                )

        idempotent(
            idempotencyStore,
            requestFingerprint = "vehicle-ping:$buyerUserId:$vehicleId:${Json.encodeToString(request)}",
            shouldRequireKey = true,
        ) {
            val pingResult =
                vehiclePingService.ping(
                    buyerUserId = buyerUserId,
                    vehicleId = vehicleId,
                    latitude = request.latitude,
                    longitude = request.longitude,
                )
            pingResult.fold(
                onSuccess = { outcome ->
                    IdempotentResult(
                        statusCode = HttpStatusCode.Accepted,
                        body = "",
                        afterCommitBestEffort = { vehiclePingService.dispatchPing(outcome) },
                    )
                },
                onError = { error ->
                    idempotentProblem(
                        statusCode = error.toHttpStatusCode(),
                        code = error.name,
                        shouldCacheResponse = error != PingError.COOLDOWN_ACTIVE,
                    )
                },
            )
        }
    }
}

private fun Route.vehiclePingLiveRoute(
    hub: VehiclePingHub,
    accessTokenSessionValidator: AccessTokenSessionValidator,
    sseLimiter: SseConnectionLimiter,
) {
    route(VEHICLE_PING_LIVE_PATH) {
        enforceSseConnectionLimit(sseLimiter)

        sseWithConventions {
            val vendorUserId = call.currentUserIdOrNull() ?: return@sseWithConventions
            val familyId = call.currentTokenFamilyIdOrNull() ?: return@sseWithConventions
            val accessTokenExpiresAt = call.currentJwtExpiresAtOrNull() ?: return@sseWithConventions
            val remainingTokenValidity =
                accessTokenSessionValidator.remainingValidity(
                    userId = vendorUserId,
                    familyId = familyId,
                    expiresAt = accessTokenExpiresAt,
                ) ?: return@sseWithConventions

            heartbeat { period = SSE_HEARTBEAT_PERIOD }
            send(ServerSentEvent(retry = defaultSseRetryMillis()))

            withTimeoutOrNull(remainingTokenValidity) {
                runSseCollectionWithReconnectWarning(
                    remainingTokenValidity = remainingTokenValidity,
                    sendReconnectEvent = { send(ServerSentEvent(event = SSE_EVENT_RECONNECT)) },
                ) {
                    hub.subscribe(vendorUserId).collectWhileAccessSessionActive(
                        userId = vendorUserId,
                        familyId = familyId,
                        accessTokenExpiresAt = accessTokenExpiresAt,
                        validator = accessTokenSessionValidator,
                    ) { notification ->
                        send(
                            ServerSentEvent(
                                data = Json.encodeToString(notification.toResponseDto()),
                                event = SSE_EVENT_PING,
                            ),
                        )
                    }
                }
            }
        }
    }
}

private fun PingError.toHttpStatusCode() =
    when (this) {
        PingError.VEHICLE_NOT_FOUND -> HttpStatusCode.NotFound
        PingError.VEHICLE_NOT_ACTIVE -> HttpStatusCode.Conflict
        PingError.COOLDOWN_ACTIVE -> HttpStatusCode.TooManyRequests
    }
