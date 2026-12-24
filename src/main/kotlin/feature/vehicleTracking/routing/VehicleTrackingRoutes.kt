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
import com.mozgobolt.feature.vehicleTracking.domain.NearbyLocationFeed
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingService
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryError
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveChange
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEvent
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEventBatch
import com.mozgobolt.feature.vehicleTracking.routing.dto.request.TelemetryBatchRequestDto
import com.mozgobolt.feature.vehicleTracking.routing.dto.response.LiveDiscoveryAreaResponseDto
import com.mozgobolt.feature.vehicleTracking.routing.dto.response.VehicleLocationBatchResponseDto
import com.mozgobolt.feature.vehicleTracking.routing.dto.response.VehicleLocationResponseDto
import com.mozgobolt.feature.vehicleTracking.routing.dto.response.toLiveResponseDto
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.isHandled
import io.ktor.server.auth.AuthenticationChecked
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.server.sse.ServerSSESession
import io.ktor.server.sse.heartbeat
import io.ktor.sse.ServerSentEvent
import io.ktor.util.AttributeKey
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.time.Instant
import kotlin.time.Duration

const val VEHICLE_TRACKING_LIVE_PATH = "/vehicle-tracking/live"

private const val SSE_EVENT_SNAPSHOT = "snapshot"
private const val SSE_EVENT_UPDATES = "updates"
private const val QUERY_PARAM_SCOPE = "scope"
private const val QUERY_PARAM_LAT = "lat"
private const val QUERY_PARAM_LON = "lon"
private const val QUERY_PARAM_RADIUS_KM = "radiusKm"
private val nearbyQueryParameters = listOf(QUERY_PARAM_SCOPE, QUERY_PARAM_LAT, QUERY_PARAM_LON, QUERY_PARAM_RADIUS_KM)

private const val ERROR_CODE_INVALID_REQUEST = "INVALID_REQUEST"
private val nearbyLiveRequestKey = AttributeKey<LiveRequest.Nearby>("NearbyLiveRequest")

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
        install(ValidateNearbyLiveQuery)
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
            val nearbyRequest = call.attributes[nearbyLiveRequestKey]
            val sink =
                LiveEventSink(
                    sendReconnectEvent = { send(ServerSentEvent(event = SSE_EVENT_RECONNECT)) },
                    sendUpdates = { updates -> sendUpdates(session, updates) },
                )

            heartbeat { period = SSE_HEARTBEAT_PERIOD }
            val events =
                flow {
                    hub.openNearby(
                        nearbyRequest.latitude,
                        nearbyRequest.longitude,
                        nearbyRequest.radiusKm,
                    ).use { feed ->
                        if (!sendSnapshot(session, nearbyRequest, feed)) return@flow
                        runSseCollectionWithReconnectWarning(remainingTokenValidity, sink.sendReconnectEvent) {
                            emitAll(feed.eventBatches)
                        }
                    }
                }
            collectVehicleTrackingLiveEvents(
                events = events,
                session = AccessTokenSession(userId, familyId, accessTokenExpiresAt),
                remainingTokenValidity = remainingTokenValidity,
                accessTokenSessionValidator = accessTokenSessionValidator,
                sink = sink,
            )
        }
    }
}

private suspend fun sendSnapshot(
    session: ServerSSESession,
    area: LiveRequest.Nearby,
    feed: NearbyLocationFeed,
): Boolean {
    val asOf = Instant.now()
    val updates = feed.snapshotForDelivery()
    val batch =
        VehicleLocationBatchResponseDto(
            positions = updates.mapNotNull { it.toLiveResponseDto(asOf) },
            offlineVehicleIds = emptyList(),
            area = LiveDiscoveryAreaResponseDto(area.latitude, area.longitude, area.radiusKm),
        )
    val snapshot =
        ServerSentEvent(
            data = Json.encodeToString(batch),
            event = SSE_EVENT_SNAPSHOT,
            retry = defaultSseRetryMillis(),
        )
    if (!feed.canDeliverSnapshot(updates)) {
        session.send(ServerSentEvent(event = SSE_EVENT_RECONNECT, retry = defaultSseRetryMillis()))
        return false
    }
    currentCoroutineContext().ensureActive()
    session.send(snapshot)
    return true
}

private suspend fun sendUpdates(
    session: ServerSSESession,
    events: List<VehicleLiveChange>,
) {
    if (events.isEmpty()) return

    val asOf = Instant.now()
    val positions = mutableListOf<VehicleLocationResponseDto>()
    val offlineVehicleIds = mutableListOf<Long>()
    for (event in events) {
        val position =
            when (event) {
                is VehicleLiveEvent.Position -> event.update.toLiveResponseDto(asOf)
                is VehicleLiveEvent.Offline -> null
            }
        if (position == null) {
            offlineVehicleIds += event.vehicleId
        } else {
            positions += position
        }
    }

    val batch =
        VehicleLocationBatchResponseDto(
            positions = positions,
            offlineVehicleIds = offlineVehicleIds,
        )
    val update = ServerSentEvent(data = Json.encodeToString(batch), event = SSE_EVENT_UPDATES)
    currentCoroutineContext().ensureActive()
    session.send(update)
}

private val ValidateNearbyLiveQuery =
    createRouteScopedPlugin("ValidateNearbyLiveQuery") {
        on(AuthenticationChecked) { call ->
            if (call.response.isCommitted || call.isHandled) return@on
            when (val request = parseNearbyQuery(call.request.queryParameters)) {
                is LiveRequest.Nearby -> {
                    call.attributes.put(nearbyLiveRequestKey, request)
                }

                is LiveRequest.Invalid -> {
                    call.respondProblem(
                        status = HttpStatusCode.BadRequest,
                        code = ERROR_CODE_INVALID_REQUEST,
                        detail = request.reason,
                    )
                }
            }
        }
    }

private fun parseNearbyQuery(query: Parameters): LiveRequest {
    val repeated = nearbyQueryParameters.firstOrNull { query.getAll(it).orEmpty().size > 1 }
    if (repeated != null) return LiveRequest.Invalid("$repeated must not appear more than once")

    return parseLiveRequest(
        scope = query[QUERY_PARAM_SCOPE],
        lat = query[QUERY_PARAM_LAT],
        lon = query[QUERY_PARAM_LON],
        radiusKm = query[QUERY_PARAM_RADIUS_KM],
    )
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
    events: Flow<VehicleLiveEventBatch>,
    session: AccessTokenSession,
    remainingTokenValidity: Duration,
    accessTokenSessionValidator: AccessTokenSessionValidator,
    sink: LiveEventSink,
) {
    withTimeoutOrNull(remainingTokenValidity) {
        val outgoingBatches =
            events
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
