/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.routing

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.modules.plugin.SSE_EVENT_RECONNECT
import com.mozgobolt.core.modules.plugin.SseConnectionLimiter
import com.mozgobolt.core.modules.plugin.defaultSseRetryMillis
import com.mozgobolt.core.modules.plugin.enforceSseConnectionLimit
import com.mozgobolt.core.modules.plugin.guardedSseWithConventions
import com.mozgobolt.core.modules.plugin.runSseCollectionWithReconnectWarning
import com.mozgobolt.core.routing.dto.response.ProblemFieldError
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.DeviceIdHeaderResult
import com.mozgobolt.core.utility.functions.collectWhileAccessSessionActive
import com.mozgobolt.core.utility.functions.currentJwtExpiresAtOrNull
import com.mozgobolt.core.utility.functions.currentTokenFamilyIdOrNull
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.parseDeviceIdHeader
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.core.utility.functions.runWithCleanup
import com.mozgobolt.feature.sync.domain.PubNubSyncService
import com.mozgobolt.feature.sync.domain.SyncEventHub
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.PubNubSyncError
import com.mozgobolt.feature.sync.domain.model.SyncHint
import com.mozgobolt.feature.sync.domain.model.isOwnAction
import com.mozgobolt.feature.sync.routing.dto.response.toResponseDto
import com.mozgobolt.feature.user.routing.anyAuthenticatedRole
import com.mozgobolt.feature.user.routing.requireVerifiedEmail
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.isHandled
import io.ktor.server.auth.AuthenticationChecked
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.sse.ServerSSESession
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import kotlin.time.Duration

const val SYNC_LIVE_PATH = "/sync/live"
const val PUBNUB_SYNC_ACCESS_PATH = "/sync/pubnub-access"

private const val SSE_EVENT_CHANGED = "changed"
private const val LAST_EVENT_ID_HEADER = "Last-Event-ID"
private const val PUBNUB_SYNC_TOKEN_TTL_MINUTES = 5L
private const val INVALID_SYNC_CURSOR_CODE = "INVALID_SYNC_CURSOR"
private const val INVALID_SYNC_LIMIT_CODE = "INVALID_SYNC_LIMIT"
private const val SINCE_PARAM = "since"
private const val LIMIT_PARAM = "limit"
private const val SINCE_POINTER = "/since"
private const val LIMIT_POINTER = "/limit"
private const val MAX_SYNC_PAGE_SIZE = 500

fun Route.syncRoutes(
    syncService: SyncService,
    syncEventHub: SyncEventHub,
    accessTokenSessionValidator: AccessTokenSessionValidator,
    pubNubSyncService: PubNubSyncService,
    isUserEmailVerified: suspend (Long) -> Boolean,
    sseLimiter: SseConnectionLimiter = SseConnectionLimiter(),
) {
    protectedApi {
        anyAuthenticatedRole {
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before syncing data",
            ) {
                get(PUBNUB_SYNC_ACCESS_PATH) {
                    respondPubNubSyncAccess(call, pubNubSyncService, accessTokenSessionValidator)
                }
                get("/sync") {
                    val userId = call.currentUserIdOrNull() ?: return@get call.respondUnauthorized()
                    val query = parseSyncQueryOrRespond(call) ?: return@get

                    val page = syncService.changesSince(userId = userId, cursor = query.since, limit = query.limit)
                    call.respond(HttpStatusCode.OK, page.toResponseDto())
                }
                registerSyncLiveRoute(syncService, syncEventHub, accessTokenSessionValidator, sseLimiter)
            }
        }
    }
}

private fun Route.installDeviceIdHeaderValidation() {
    install(
        createRouteScopedPlugin("DeviceIdHeaderValidation") {
            on(AuthenticationChecked) { call ->
                if (call.response.isCommitted || call.isHandled) return@on
                if (call.parseDeviceIdHeader() is DeviceIdHeaderResult.Invalid) {
                    call.respondProblem(
                        status = HttpStatusCode.BadRequest,
                        code = "INVALID_DEVICE_ID",
                        detail = "X-Device-Id header is invalid",
                    )
                }
            }
        },
    )
}

private fun Route.registerSyncLiveRoute(
    syncService: SyncService,
    syncEventHub: SyncEventHub,
    accessTokenSessionValidator: AccessTokenSessionValidator,
    sseLimiter: SseConnectionLimiter,
) {
    route(SYNC_LIVE_PATH) {
        installDeviceIdHeaderValidation()
        enforceSseConnectionLimit(sseLimiter)
        guardedSseWithConventions {
            val userId = call.currentUserIdOrNull() ?: return@guardedSseWithConventions
            val familyId = call.currentTokenFamilyIdOrNull() ?: return@guardedSseWithConventions
            val accessTokenExpiresAt = call.currentJwtExpiresAtOrNull() ?: return@guardedSseWithConventions
            val myDeviceId = (call.parseDeviceIdHeader() as? DeviceIdHeaderResult.Valid)?.value
            val rawLastEventId = call.request.headers[LAST_EVENT_ID_HEADER]?.trim().orEmpty()
            val lastEventId = rawLastEventId.toLongOrNull()?.takeIf { it >= 0L }
            val remainingTokenValidity =
                accessTokenSessionValidator.remainingValidity(
                    userId = userId,
                    familyId = familyId,
                    expiresAt = accessTokenExpiresAt,
                ) ?: return@guardedSseWithConventions

            send(ServerSentEvent(retry = defaultSseRetryMillis()))
            val sessionContext =
                SyncLiveContext(
                    userId = userId,
                    familyId = familyId,
                    accessTokenExpiresAt = accessTokenExpiresAt,
                    myDeviceId = myDeviceId,
                    lastEventId = lastEventId,
                    remainingTokenValidity = remainingTokenValidity,
                )
            streamSyncLiveEvents(
                session = this,
                syncService = syncService,
                syncEventHub = syncEventHub,
                accessTokenSessionValidator = accessTokenSessionValidator,
                context = sessionContext,
            )
        }
    }
}

private data class SyncLiveContext(
    val userId: Long,
    val familyId: String,
    val accessTokenExpiresAt: Instant,
    val myDeviceId: String?,
    val lastEventId: Long?,
    val remainingTokenValidity: Duration,
)

private suspend fun streamSyncLiveEvents(
    session: ServerSSESession,
    syncService: SyncService,
    syncEventHub: SyncEventHub,
    accessTokenSessionValidator: AccessTokenSessionValidator,
    context: SyncLiveContext,
) {
    coroutineScope {
        // Conflated O(1) buffer prevents slow readers from accumulating unbounded heap while
        // preserving the newest event ID so clients still pull all missed changes via GET /sync.
        val incomingHints = Channel<SyncHint>(Channel.CONFLATED)
        // Start collecting before catch-up so concurrent commits are buffered instead of dropped.
        val collectorJob =
            launch(start = CoroutineStart.UNDISPATCHED) {
                syncEventHub.subscribe(context.userId).collectWhileAccessSessionActive(
                    userId = context.userId,
                    familyId = context.familyId,
                    accessTokenExpiresAt = context.accessTokenExpiresAt,
                    validator = accessTokenSessionValidator,
                ) { hint ->
                    if (!hint.isOwnAction(context.myDeviceId)) {
                        incomingHints.trySend(hint)
                    }
                }
                incomingHints.close()
            }
        runWithCleanup(
            cleanup = {
                collectorJob.cancel()
                incomingHints.close()
            },
        ) {
            val lastEventId = context.lastEventId
            if (lastEventId != null) {
                emitCatchUpChangedIfNeeded(syncService, context.userId, lastEventId) { session.send(it) }
            }
            collectBufferedHints(
                session = session,
                incomingHints = incomingHints,
                remainingTokenValidity = context.remainingTokenValidity,
            )
        }
    }
}

private suspend fun collectBufferedHints(
    session: ServerSSESession,
    incomingHints: Channel<SyncHint>,
    remainingTokenValidity: Duration,
) {
    withTimeoutOrNull(remainingTokenValidity) {
        runSseCollectionWithReconnectWarning(
            remainingTokenValidity = remainingTokenValidity,
            sendReconnectEvent = { session.send(ServerSentEvent(event = SSE_EVENT_RECONNECT)) },
        ) {
            for (hint in incomingHints) {
                val encodedId = hint.eventId.toString()
                session.send(ServerSentEvent(id = encodedId, data = encodedId, event = SSE_EVENT_CHANGED))
            }
        }
    }
}

private suspend fun emitCatchUpChangedIfNeeded(
    syncService: SyncService,
    userId: Long,
    lastEventId: Long,
    sendEvent: suspend (ServerSentEvent) -> Unit,
) {
    val newerEvent = syncService.changesSince(userId = userId, cursor = lastEventId, limit = 1).events.lastOrNull()
    if (newerEvent != null) {
        val encodedId = newerEvent.id.toString()
        sendEvent(ServerSentEvent(id = encodedId, data = encodedId, event = SSE_EVENT_CHANGED))
    }
}

private suspend fun respondPubNubSyncAccess(
    call: ApplicationCall,
    pubNubSyncService: PubNubSyncService,
    accessTokenSessionValidator: AccessTokenSessionValidator,
) {
    val userId = call.currentUserIdOrNull() ?: return call.respondUnauthorized()
    val familyId = call.currentTokenFamilyIdOrNull() ?: return call.respondUnauthorized()
    val accessTokenExpiresAt = call.currentJwtExpiresAtOrNull() ?: return call.respondUnauthorized()
    val remainingTokenValidity =
        accessTokenSessionValidator.remainingValidity(
            userId = userId,
            familyId = familyId,
            expiresAt = accessTokenExpiresAt,
        ) ?: return call.respondUnauthorized()

    if (!pubNubSyncService.enabled) {
        return call.respondProblem(
            status = HttpStatusCode.ServiceUnavailable,
            code = PubNubSyncError.DISABLED.name,
        )
    }

    val tokenTtlMinutes = minOf(PUBNUB_SYNC_TOKEN_TTL_MINUTES, remainingTokenValidity.inWholeMinutes)
    if (tokenTtlMinutes < 1) return call.respondUnauthorized()

    val result =
        pubNubSyncService.issueReadAccess(
            userId = userId,
            clientUserId = familyId,
            ttlMinutes = tokenTtlMinutes.toInt(),
        )
    result.fold(
        onSuccess = { access -> call.respond(HttpStatusCode.OK, access.toResponseDto()) },
        onError = { error ->
            call.respondProblem(status = HttpStatusCode.ServiceUnavailable, code = error.name)
        },
    )
}

private data class SyncPullQuery(
    val since: Long,
    val limit: Int?,
)

private data class SyncQueryFailure(
    val pointer: String,
    val code: String,
    val detail: String,
)

private suspend fun parseSyncQueryOrRespond(call: ApplicationCall): SyncPullQuery? {
    val since =
        when (val sinceResult = parseSyncSince(call.request.queryParameters.getAll(SINCE_PARAM))) {
            is AppResult.Success -> {
                sinceResult.data
            }

            is AppResult.Error -> {
                respondSyncQueryFailure(call, sinceResult.errorType)
                return null
            }
        }
    val limit =
        when (val limitResult = parseSyncLimit(call.request.queryParameters.getAll(LIMIT_PARAM))) {
            is AppResult.Success -> {
                limitResult.data
            }

            is AppResult.Error -> {
                respondSyncQueryFailure(call, limitResult.errorType)
                return null
            }
        }
    return SyncPullQuery(since = since, limit = limit)
}

private suspend fun respondSyncQueryFailure(
    call: ApplicationCall,
    failure: SyncQueryFailure,
) {
    call.respondProblem(
        status = HttpStatusCode.BadRequest,
        code = failure.code,
        detail = failure.detail,
        errors =
            listOf(
                ProblemFieldError(
                    pointer = failure.pointer,
                    code = failure.code,
                    detail = failure.detail,
                ),
            ),
    )
}

private fun parseSyncSince(rawValues: List<String>?): AppResult<Long, SyncQueryFailure> =
    when {
        rawValues.isNullOrEmpty() -> {
            AppResult.Success(0L)
        }

        rawValues.size > 1 -> {
            AppResult.Error(
                SyncQueryFailure(
                    pointer = SINCE_POINTER,
                    code = INVALID_SYNC_CURSOR_CODE,
                    detail = "Duplicate since query parameter",
                ),
            )
        }

        else -> {
            val raw = rawValues.single()
            val parsed = raw.toLongOrNull()?.takeIf { raw.trim() == raw && it >= 0L }
            if (parsed == null) {
                AppResult.Error(
                    SyncQueryFailure(
                        pointer = SINCE_POINTER,
                        code = INVALID_SYNC_CURSOR_CODE,
                        detail = "since must be a non-negative integer",
                    ),
                )
            } else {
                AppResult.Success(parsed)
            }
        }
    }

private fun parseSyncLimit(rawValues: List<String>?): AppResult<Int?, SyncQueryFailure> =
    when {
        rawValues.isNullOrEmpty() -> {
            AppResult.Success(null)
        }

        rawValues.size > 1 -> {
            AppResult.Error(
                SyncQueryFailure(
                    pointer = LIMIT_POINTER,
                    code = INVALID_SYNC_LIMIT_CODE,
                    detail = "Duplicate limit query parameter",
                ),
            )
        }

        else -> {
            val raw = rawValues.single()
            val parsed = raw.toIntOrNull()?.takeIf { raw.trim() == raw && it >= 1 }
            if (parsed == null) {
                AppResult.Error(
                    SyncQueryFailure(
                        pointer = LIMIT_POINTER,
                        code = INVALID_SYNC_LIMIT_CODE,
                        detail = "limit must be a positive integer",
                    ),
                )
            } else {
                AppResult.Success(parsed.coerceAtMost(MAX_SYNC_PAGE_SIZE))
            }
        }
    }
