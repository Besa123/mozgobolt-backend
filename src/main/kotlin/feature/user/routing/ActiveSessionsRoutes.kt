/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.limitedDelete
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.currentTokenFamilyIdOrNull
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.core.utility.functions.runSyncCatching
import com.mozgobolt.feature.user.domain.UserSessionService
import com.mozgobolt.feature.user.domain.model.SessionRevocationError
import com.mozgobolt.feature.user.routing.dto.response.ActiveSessionsResponseDto
import com.mozgobolt.feature.user.routing.dto.response.toResponseDto
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import java.util.UUID

internal fun Route.activeSessionRoutes(userSessionService: UserSessionService) {
    protectedApi {
        anyAuthenticatedRole {
            route(ACCOUNT_ROUTE_PREFIX) {
                get("/sessions") {
                    val userId = call.currentUserIdOrNull() ?: return@get call.respondUnauthorized()
                    val currentFamilyId = call.currentTokenFamilyIdOrNull() ?: return@get call.respondUnauthorized()
                    val sessions =
                        userSessionService.listActiveSessions(
                            userId = userId,
                            currentFamilyId = currentFamilyId,
                        )
                    call.respond(
                        HttpStatusCode.OK,
                        ActiveSessionsResponseDto(sessions = sessions.map { it.toResponseDto() }),
                    )
                }

                limitedDelete("/sessions/{familyId}", timeout = RequestTimeout.FAST) {
                    handleRevokeSession(userSessionService)
                }
            }
        }
    }
}

private suspend fun RoutingContext.handleRevokeSession(userSessionService: UserSessionService) {
    val userId = call.currentUserIdOrNull() ?: return call.respondUnauthorized()
    val currentFamilyId = call.currentTokenFamilyIdOrNull() ?: return call.respondUnauthorized()
    val familyId = parseCanonicalUuidOrNull(call.parameters["familyId"])
    if (familyId == null) {
        call.respondProblem(
            status = HttpStatusCode.BadRequest,
            code = "INVALID_SESSION_ID",
            detail = "Session familyId must be a canonical UUID",
        )
        return
    }
    userSessionService.revokeSession(userId = userId, familyId = familyId).fold(
        onSuccess = {
            if (
                familyId == currentFamilyId &&
                shouldClearRefreshCookie(call, userSessionService, userId, expectedFamilyId = familyId)
            ) {
                call.clearRefreshTokenCookie()
            }
            call.respond(HttpStatusCode.NoContent)
        },
        onError = { error ->
            when (error) {
                SessionRevocationError.SESSION_NOT_FOUND -> {
                    call.respondProblem(status = HttpStatusCode.NotFound, code = error.name)
                }
            }
        },
    )
}

private fun parseCanonicalUuidOrNull(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val parsed: UUID = runSyncCatching { UUID.fromString(raw) }.getOrNull() ?: return null
    return if (parsed.toString() == raw) raw else null
}
