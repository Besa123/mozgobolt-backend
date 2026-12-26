/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.routing

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.idempotency.IdempotentResult
import com.mozgobolt.core.data.idempotency.idempotent
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.GuardedSseSession
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.SSE_EVENT_RECONNECT
import com.mozgobolt.core.modules.plugin.SseConnectionLimiter
import com.mozgobolt.core.modules.plugin.TELEMETRY_POINTS_LIMIT
import com.mozgobolt.core.modules.plugin.TELEMETRY_POINTS_MAX_PER_WINDOW
import com.mozgobolt.core.modules.plugin.TELEMETRY_POINTS_WINDOW
import com.mozgobolt.core.modules.plugin.WeightedRateLimitPolicy
import com.mozgobolt.core.modules.plugin.consumeWeightedRateLimit
import com.mozgobolt.core.modules.plugin.defaultSseRetryMillis
import com.mozgobolt.core.modules.plugin.enforceSseConnectionLimit
import com.mozgobolt.core.modules.plugin.guardedSseWithConventions
import com.mozgobolt.core.modules.plugin.runSseCollectionWithReconnectWarning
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
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import com.mozgobolt.feature.vehicleTracking.domain.NearbyLocationFeed
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingService
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryError
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveChange
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEvent
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEventBatch
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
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
import io.ktor.sse.ServerSentEvent
import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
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
    liveVehicleAliasCodec: LiveVehicleAliasCodec = LiveVehicleAliasCodec.ephemeralFallback(),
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
                vehicleTrackingLiveRoute(hub, accessTokenSessionValidator, sseLimiter, liveVehicleAliasCodec)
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
    liveVehicleAliasCodec: LiveVehicleAliasCodec,
) {
    route(VEHICLE_TRACKING_LIVE_PATH) {
        install(ValidateNearbyLiveQuery)
        enforceSseConnectionLimit(sseLimiter)

        guardedSseWithConventions {
            val userId = call.currentUserIdOrNull() ?: return@guardedSseWithConventions
            val familyId = call.currentTokenFamilyIdOrNull() ?: return@guardedSseWithConventions
            val accessTokenExpiresAt = call.currentJwtExpiresAtOrNull() ?: return@guardedSseWithConventions
            val remainingTokenValidity =
                accessTokenSessionValidator.remainingValidity(
                    userId = userId,
                    familyId = familyId,
                    expiresAt = accessTokenExpiresAt,
                ) ?: return@guardedSseWithConventions

            val session = this
            val nearbyRequest = call.attributes[nearbyLiveRequestKey]
            val aliasTracker = LiveStreamAliasTracker(liveVehicleAliasCodec)

            val events =
                flow {
                    hub.openNearby(
                        nearbyRequest.latitude,
                        nearbyRequest.longitude,
                        nearbyRequest.radiusKm,
                    ).use { feed ->
                        if (
                            !sendSnapshot(
                                session = session,
                                area = nearbyRequest,
                                feed = feed,
                                aliasTracker = aliasTracker,
                            )
                        ) {
                            return@flow
                        }
                        runSseCollectionWithReconnectWarning(remainingTokenValidity, { sendResync(session) }) {
                            emitAll(
                                feed.eventBatches.takeWhile { batch ->
                                    sendLiveBatch(
                                        session = session,
                                        feed = feed,
                                        batch = batch,
                                        aliasTracker = aliasTracker,
                                    )
                                },
                            )
                        }
                    }
                }
            collectVehicleTrackingLiveEvents(
                events = events,
                session = AccessTokenSession(userId, familyId, accessTokenExpiresAt),
                remainingTokenValidity = remainingTokenValidity,
                accessTokenSessionValidator = accessTokenSessionValidator,
            )
        }
    }
}

private suspend fun sendSnapshot(
    session: GuardedSseSession,
    area: LiveRequest.Nearby,
    feed: NearbyLocationFeed,
    aliasTracker: LiveStreamAliasTracker,
): Boolean {
    val asOf = Instant.now()
    val updates = feed.snapshotForDelivery()
    val batch = aliasTracker.buildSnapshotBatch(updates = updates, area = area, asOf = asOf)
    val snapshot =
        ServerSentEvent(
            data = Json.encodeToString(batch),
            event = SSE_EVENT_SNAPSHOT,
            retry = defaultSseRetryMillis(),
        )
    return sendLocationFrame(session = session, feed = feed, frame = snapshot, positions = updates)
}

private suspend fun sendUpdates(
    session: GuardedSseSession,
    feed: NearbyLocationFeed,
    events: List<VehicleLiveChange>,
    aliasTracker: LiveStreamAliasTracker,
): Boolean {
    if (events.isEmpty()) return true

    val (batch, visible) = aliasTracker.buildUpdatesBatch(events = events, asOf = Instant.now())
    val update = ServerSentEvent(data = Json.encodeToString(batch), event = SSE_EVENT_UPDATES)
    return sendLocationFrame(session = session, feed = feed, frame = update, positions = visible)
}

private suspend fun sendLocationFrame(
    session: GuardedSseSession,
    feed: NearbyLocationFeed,
    frame: ServerSentEvent,
    positions: List<VehicleLocationUpdate>,
): Boolean {
    val wasAccepted = session.sendGuarded(frame) { handoff -> feed.handoffIfVisible(positions, handoff) }
    if (!wasAccepted) sendResync(session)
    return wasAccepted
}

private suspend fun sendResync(session: GuardedSseSession) {
    session.send(ServerSentEvent(event = SSE_EVENT_RECONNECT, retry = defaultSseRetryMillis()))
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

private suspend fun collectVehicleTrackingLiveEvents(
    events: Flow<VehicleLiveEventBatch>,
    session: AccessTokenSession,
    remainingTokenValidity: Duration,
    accessTokenSessionValidator: AccessTokenSessionValidator,
) {
    withTimeoutOrNull(remainingTokenValidity) {
        // SSE writes run upstream; this collector keeps checking the token session.
        events.collectWhileAccessSessionActive(
            userId = session.userId,
            familyId = session.familyId,
            accessTokenExpiresAt = session.expiresAt,
            validator = accessTokenSessionValidator,
            action = {},
        )
    }
}

private suspend fun sendLiveBatch(
    session: GuardedSseSession,
    feed: NearbyLocationFeed,
    batch: VehicleLiveEventBatch,
    aliasTracker: LiveStreamAliasTracker,
): Boolean =
    when (batch) {
        is VehicleLiveEventBatch.Changes -> {
            sendUpdates(
                session = session,
                feed = feed,
                events = batch.events,
                aliasTracker = aliasTracker,
            )
        }

        VehicleLiveEventBatch.ResyncRequired -> {
            sendResync(session)
            false
        }
    }

private class LiveStreamAliasTracker(
    private val aliasCodec: LiveVehicleAliasCodec,
) {
    private val activeAliasByVehicleId = HashMap<Long, String>()

    fun buildSnapshotBatch(
        updates: List<VehicleLocationUpdate>,
        area: LiveRequest.Nearby,
        asOf: Instant,
    ): VehicleLocationBatchResponseDto {
        val positions =
            updates.mapNotNull { update ->
                update.toLiveResponseDto(asOf = asOf, aliasCodec = aliasCodec)?.also { dto ->
                    activeAliasByVehicleId[update.vehicleId] = dto.vehicleAlias
                }
            }
        return VehicleLocationBatchResponseDto(
            positions = positions,
            offlineVehicleAliases = emptyList(),
            area = LiveDiscoveryAreaResponseDto(area.latitude, area.longitude, area.radiusKm),
        )
    }

    fun buildUpdatesBatch(
        events: List<VehicleLiveChange>,
        asOf: Instant,
    ): Pair<VehicleLocationBatchResponseDto, List<VehicleLocationUpdate>> {
        val positions = mutableListOf<VehicleLocationResponseDto>()
        val visible = mutableListOf<VehicleLocationUpdate>()
        val offlineAliases = LinkedHashSet<String>()
        for (event in events) {
            when (event) {
                is VehicleLiveEvent.Position -> {
                    recordPositionEvent(
                        update = event.update,
                        asOf = asOf,
                        positions = positions,
                        visible = visible,
                        offlineAliases = offlineAliases,
                    )
                }

                is VehicleLiveEvent.Offline -> {
                    val alias =
                        activeAliasByVehicleId.remove(event.vehicleId)
                            ?: aliasCodec.encode(vehicleId = event.vehicleId, assignmentId = null, asOf = asOf)
                    offlineAliases += alias
                }
            }
        }
        return VehicleLocationBatchResponseDto(
            positions = positions,
            offlineVehicleAliases = offlineAliases.toList(),
        ) to visible
    }

    private fun recordPositionEvent(
        update: VehicleLocationUpdate,
        asOf: Instant,
        positions: MutableList<VehicleLocationResponseDto>,
        visible: MutableList<VehicleLocationUpdate>,
        offlineAliases: MutableSet<String>,
    ) {
        val dto = update.toLiveResponseDto(asOf = asOf, aliasCodec = aliasCodec)
        if (dto == null) {
            val expiredAlias =
                activeAliasByVehicleId.remove(update.vehicleId)
                    ?: aliasCodec.encode(vehicleId = update.vehicleId, assignmentId = update.assignmentId, asOf = asOf)
            offlineAliases += expiredAlias
            return
        }
        val previousAlias = activeAliasByVehicleId.put(update.vehicleId, dto.vehicleAlias)
        if (previousAlias != null && previousAlias != dto.vehicleAlias) {
            offlineAliases += previousAlias
        }
        visible += update
        positions += dto
    }
}

private fun TelemetryError.toHttpStatusCode() =
    when (this) {
        TelemetryError.NOT_LINKED_TO_VEHICLE -> HttpStatusCode.Conflict
        TelemetryError.SHIFT_OWNED_BY_ANOTHER_SESSION -> HttpStatusCode.Conflict
        TelemetryError.PROCESSING_RESTRICTED -> HttpStatusCode.Forbidden
    }
