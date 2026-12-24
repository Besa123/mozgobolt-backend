/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.routing

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.idempotency.IdempotentResult
import com.mozgobolt.core.data.idempotency.idempotent
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.SSE_EVENT_RECONNECT
import com.mozgobolt.core.modules.plugin.SSE_HEARTBEAT_PERIOD
import com.mozgobolt.core.modules.plugin.SseConnectionLimiter
import com.mozgobolt.core.modules.plugin.TELEMETRY_POINTS_LIMIT
import com.mozgobolt.core.modules.plugin.TELEMETRY_POINTS_MAX_PER_WINDOW
import com.mozgobolt.core.modules.plugin.TELEMETRY_POINTS_WINDOW
import com.mozgobolt.core.modules.plugin.WeightedRateLimitPolicy
import com.mozgobolt.core.modules.plugin.consumeWeightedRateLimit
import com.mozgobolt.core.modules.plugin.defaultSseRetryMillis
import com.mozgobolt.core.modules.plugin.enforceSseConnectionLimit
import com.mozgobolt.core.modules.plugin.runSseCollectionWithReconnectWarning
import com.mozgobolt.core.modules.plugin.sseWithConventions
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.routing.dto.response.ProblemJson
import com.mozgobolt.core.routing.dto.response.idempotentProblem
import com.mozgobolt.core.routing.dto.response.problemDetails
import com.mozgobolt.core.utility.functions.collectWhileAccessSessionActive
import com.mozgobolt.core.utility.functions.currentJwtExpiresAtOrNull
import com.mozgobolt.core.utility.functions.currentTokenFamilyIdOrNull
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.user.routing.buyerOnly
import com.mozgobolt.feature.user.routing.requireVerifiedEmail
import com.mozgobolt.feature.user.routing.vendorOnly
import com.mozgobolt.feature.vehicleTracking.domain.NearbyLocationFeed
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingService
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryError
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveChange
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEvent
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEventBatch
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.routing.dto.request.TelemetryBatchRequestDto
import com.mozgobolt.feature.vehicleTracking.routing.dto.response.VehicleLocationBatchResponseDto
import com.mozgobolt.feature.vehicleTracking.routing.dto.response.VehicleLocationResponseDto
import com.mozgobolt.feature.vehicleTracking.routing.dto.response.toResponseDto
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.path
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.server.sse.ServerSSESession
import io.ktor.server.sse.heartbeat
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.time.Instant
import kotlin.time.Duration

const val VEHICLE_TRACKING_LIVE_PATH = "/vehicle-tracking/live"

private const val SSE_EVENT_SNAPSHOT = "snapshot"
private const val SSE_EVENT_UPDATES = "updates"
private const val SSE_EVENT_ERROR = "error"

private const val QUERY_PARAM_SCOPE = "scope"
private const val QUERY_PARAM_LAT = "lat"
private const val QUERY_PARAM_LON = "lon"
private const val QUERY_PARAM_RADIUS_KM = "radiusKm"

private const val ERROR_CODE_INVALID_REQUEST = "INVALID_REQUEST"

fun Route.vehicleTrackingRoutes(
    vehicleTrackingService: VehicleTrackingService,
    hub: VehicleLocationHub,
    accessTokenSessionValidator: AccessTokenSessionValidator,
    idempotencyStore: IdempotencyStore,
    isUserEmailVerified: suspend (Long) -> Boolean,
    sseLimiter: SseConnectionLimiter = SseConnectionLimiter(),
) {
    protectedApi {
        vendorOnly {
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before publishing vehicle telemetry",
            ) {
                vehicleTrackingTelemetryRoute(vehicleTrackingService, idempotencyStore)
            }
        }
        buyerOnly {
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before subscribing to the live map",
            ) {
                vehicleTrackingLiveRoute(hub, accessTokenSessionValidator, sseLimiter)
            }
        }
    }
}

private fun Route.vehicleTrackingTelemetryRoute(
    vehicleTrackingService: VehicleTrackingService,
    idempotencyStore: IdempotencyStore,
) {
    validatedPost<TelemetryBatchRequestDto>(
        "/vehicle-tracking/telemetry",
        BodyLimit.MEDIUM,
        RequestTimeout.STANDARD,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()
        val sessionFamilyId = call.currentTokenFamilyIdOrNull() ?: return@validatedPost call.respondUnauthorized()

        val points = request.points.map { it.toDomain() }
        val telemetryBudget =
            WeightedRateLimitPolicy(
                bucket = TELEMETRY_POINTS_LIMIT,
                limit = TELEMETRY_POINTS_MAX_PER_WINDOW,
                window = TELEMETRY_POINTS_WINDOW,
            )
        if (!consumeWeightedRateLimit(call, telemetryBudget, weight = points.size)) {
            return@validatedPost
        }

        idempotent(
            idempotencyStore,
            requestFingerprint = "$userId:$sessionFamilyId:${Json.encodeToString(request)}",
        ) {
            vehicleTrackingService.prepareTelemetry(userId, sessionFamilyId, points).fold(
                onSuccess = { plan ->
                    IdempotentResult(
                        statusCode = HttpStatusCode.Accepted,
                        body = "",
                        afterCommitBestEffort = { vehicleTrackingService.publishTelemetry(plan) },
                    )
                },
                onError = { error ->
                    idempotentProblem(
                        statusCode = error.toHttpStatusCode(),
                        code = error.name,
                        shouldCacheResponse = false,
                    )
                },
            )
        }
    }
}

private fun Route.vehicleTrackingLiveRoute(
    hub: VehicleLocationHub,
    accessTokenSessionValidator: AccessTokenSessionValidator,
    sseLimiter: SseConnectionLimiter,
) {
    route(VEHICLE_TRACKING_LIVE_PATH) {
        enforceSseConnectionLimit(sseLimiter)

        sseWithConventions {
            val userId = call.currentUserIdOrNull() ?: return@sseWithConventions
            val familyId = call.currentTokenFamilyIdOrNull() ?: return@sseWithConventions
            val accessTokenExpiresAt = call.currentJwtExpiresAtOrNull() ?: return@sseWithConventions
            val remainingTokenValidity =
                accessTokenSessionValidator.remainingValidity(
                    userId = userId,
                    familyId = familyId,
                    expiresAt = accessTokenExpiresAt,
                ) ?: return@sseWithConventions

            val session = this
            val nearbyRequest = parseNearbyLiveRequestOrRespond(session, call) ?: return@sseWithConventions

            val feed = hub.openNearby(nearbyRequest.latitude, nearbyRequest.longitude, nearbyRequest.radiusKm)
            feed.use { openedFeed ->
                heartbeat { period = SSE_HEARTBEAT_PERIOD }
                sendSnapshot(session, openedFeed.snapshot)

                collectVehicleTrackingLiveEvents(
                    feed = openedFeed,
                    session = AccessTokenSession(userId, familyId, accessTokenExpiresAt),
                    remainingTokenValidity = remainingTokenValidity,
                    accessTokenSessionValidator = accessTokenSessionValidator,
                    sink =
                        LiveEventSink(
                            sendReconnectEvent = { send(ServerSentEvent(event = SSE_EVENT_RECONNECT)) },
                            sendUpdates = { events -> sendUpdates(session, events) },
                        ),
                )
            }
        }
    }
}

private suspend fun sendSnapshot(
    session: ServerSSESession,
    updates: List<VehicleLocationUpdate>,
) {
    val batch =
        VehicleLocationBatchResponseDto(
            positions = updates.map(VehicleLocationUpdate::toResponseDto),
            offlineVehicleIds = emptyList(),
        )
    session.send(
        ServerSentEvent(
            data = Json.encodeToString(batch),
            event = SSE_EVENT_SNAPSHOT,
            retry = defaultSseRetryMillis(),
        ),
    )
}

private suspend fun sendUpdates(
    session: ServerSSESession,
    events: List<VehicleLiveChange>,
) {
    if (events.isEmpty()) return

    val positions = mutableListOf<VehicleLocationResponseDto>()
    val offlineVehicleIds = mutableListOf<Long>()
    events.forEach { event ->
        when (event) {
            is VehicleLiveEvent.Position -> positions += event.update.toResponseDto()
            is VehicleLiveEvent.Offline -> offlineVehicleIds += event.vehicleId
        }
    }

    val batch =
        VehicleLocationBatchResponseDto(
            positions = positions,
            offlineVehicleIds = offlineVehicleIds,
        )
    session.send(ServerSentEvent(data = Json.encodeToString(batch), event = SSE_EVENT_UPDATES))
}

private suspend fun parseNearbyLiveRequestOrRespond(
    session: ServerSSESession,
    call: ApplicationCall,
): LiveRequest.Nearby? {
    val liveRequest =
        parseLiveRequest(
            scope = call.request.queryParameters[QUERY_PARAM_SCOPE],
            lat = call.request.queryParameters[QUERY_PARAM_LAT],
            lon = call.request.queryParameters[QUERY_PARAM_LON],
            radiusKm = call.request.queryParameters[QUERY_PARAM_RADIUS_KM],
        )
    if (liveRequest is LiveRequest.Invalid) {
        val problem =
            problemDetails(
                status = HttpStatusCode.BadRequest,
                code = ERROR_CODE_INVALID_REQUEST,
                detail = liveRequest.reason,
                instance = call.request.path(),
            )
        session.send(ServerSentEvent(event = SSE_EVENT_ERROR, data = ProblemJson.encodeToString(problem)))
        return null
    }
    return liveRequest as LiveRequest.Nearby
}

/** Which user, token family, and expiry a live connection must revalidate. */
private data class AccessTokenSession(
    val userId: Long,
    val familyId: String,
    val expiresAt: Instant,
)

/** The outbound SSE actions used by the live collection loop. */
private data class LiveEventSink(
    val sendReconnectEvent: suspend () -> Unit,
    val sendUpdates: suspend (List<VehicleLiveChange>) -> Unit,
)

private suspend fun collectVehicleTrackingLiveEvents(
    feed: NearbyLocationFeed,
    session: AccessTokenSession,
    remainingTokenValidity: Duration,
    accessTokenSessionValidator: AccessTokenSessionValidator,
    sink: LiveEventSink,
) {
    withTimeoutOrNull(remainingTokenValidity) {
        runSseCollectionWithReconnectWarning(remainingTokenValidity, sink.sendReconnectEvent) {
            val outgoingBatches =
                feed.eventBatches
                    .onEach { batch -> sink.send(batch) }
                    .takeWhile { batch -> batch !is VehicleLiveEventBatch.ResyncRequired }
            // SSE writes run upstream; this collector keeps checking the token session.
            outgoingBatches.collectWhileAccessSessionActive(
                userId = session.userId,
                familyId = session.familyId,
                accessTokenExpiresAt = session.expiresAt,
                validator = accessTokenSessionValidator,
                action = {},
            )
        }
    }
}

private suspend fun LiveEventSink.send(batch: VehicleLiveEventBatch) {
    when (batch) {
        is VehicleLiveEventBatch.Changes -> sendUpdates(batch.events)
        VehicleLiveEventBatch.ResyncRequired -> sendReconnectEvent()
    }
}

private fun TelemetryError.toHttpStatusCode() =
    when (this) {
        TelemetryError.NOT_LINKED_TO_VEHICLE -> HttpStatusCode.Conflict
        TelemetryError.SHIFT_OWNED_BY_ANOTHER_SESSION -> HttpStatusCode.Conflict
    }
