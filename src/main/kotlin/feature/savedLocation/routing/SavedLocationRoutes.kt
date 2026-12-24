/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.savedLocation.routing

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.idempotency.idempotent
import com.mozgobolt.core.data.idempotency.idempotentResult
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.pagination.PaginationCursorContext
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.limitedDelete
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.routing.dto.response.idempotentProblem
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.routing.pagination.parseIdPaginationQueryOrRespond
import com.mozgobolt.core.routing.pagination.toPaginatedResponseDto
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.requirePositiveLongParam
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.savedLocation.domain.SavedLocationService
import com.mozgobolt.feature.savedLocation.domain.model.SavedLocationError
import com.mozgobolt.feature.savedLocation.routing.dto.request.CreateSavedLocationRequestDto
import com.mozgobolt.feature.savedLocation.routing.dto.response.toResponseDto
import com.mozgobolt.feature.user.routing.anyAuthenticatedRole
import com.mozgobolt.feature.user.routing.requireVerifiedEmail
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val INVALID_SAVED_LOCATION_ID = "INVALID_SAVED_LOCATION_ID"
private const val SAVED_LOCATIONS_ENDPOINT = "GET /api/v1/saved-locations"
private const val SAVED_LOCATIONS_SORT_SPEC = "id:asc"

fun Route.savedLocationRoutes(
    savedLocationService: SavedLocationService,
    idempotencyStore: IdempotencyStore,
    paginationCursorCodec: PaginationCursorCodec,
    isUserEmailVerified: suspend (Long) -> Boolean,
) {
    protectedApi {
        anyAuthenticatedRole {
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before managing saved locations",
            ) {
                registerCreateSavedLocationRoute(savedLocationService, idempotencyStore)
                registerListSavedLocationsRoute(savedLocationService, paginationCursorCodec)
                registerDeleteSavedLocationRoute(savedLocationService)
            }
        }
    }
}

private fun Route.registerListSavedLocationsRoute(
    savedLocationService: SavedLocationService,
    paginationCursorCodec: PaginationCursorCodec,
) {
    get("/saved-locations") {
        val userId = call.currentUserIdOrNull() ?: return@get call.respondUnauthorized()
        val context =
            PaginationCursorContext(
                endpoint = SAVED_LOCATIONS_ENDPOINT,
                principalId = userId,
                scopeKey = "",
                sortSpec = SAVED_LOCATIONS_SORT_SPEC,
            )
        val query = parseIdPaginationQueryOrRespond(paginationCursorCodec, context) ?: return@get

        val page =
            savedLocationService.listSavedLocations(
                userId = userId,
                maxPageSize = query.maxPageSize,
                cursor = query.cursor,
            )
        val response =
            page.toPaginatedResponseDto(
                codec = paginationCursorCodec,
                context = context,
                payloadOf = { IdKeysetCursor(it.id).toPayload() },
                mapItem = { it.toResponseDto() },
            )
        call.respond(HttpStatusCode.OK, response)
    }
}

private fun Route.registerDeleteSavedLocationRoute(savedLocationService: SavedLocationService) {
    limitedDelete("/saved-locations/{id}", limit = BodyLimit.TINY, timeout = RequestTimeout.FAST) {
        val userId = call.currentUserIdOrNull() ?: return@limitedDelete call.respondUnauthorized()
        val savedLocationId = call.requirePositiveLongParam("id", INVALID_SAVED_LOCATION_ID) ?: return@limitedDelete

        savedLocationService.deleteSavedLocation(userId, savedLocationId).fold(
            onSuccess = { call.respond(HttpStatusCode.NoContent) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerCreateSavedLocationRoute(
    savedLocationService: SavedLocationService,
    idempotencyStore: IdempotencyStore,
) {
    validatedPost<CreateSavedLocationRequestDto>(
        "/saved-locations",
        BodyLimit.TINY,
        RequestTimeout.STANDARD,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()

        // A network retry re-sending the same "save this location" request must not create a
        // second, identical saved location.
        idempotent(
            idempotencyStore,
            requestFingerprint = "$userId:${Json.encodeToString(request)}",
            shouldRequireKey = true,
        ) {
            val createResult =
                savedLocationService.createSavedLocation(
                    userId = userId,
                    label = request.label,
                    latitude = request.latitude,
                    longitude = request.longitude,
                    radiusKm = request.radiusKm,
                )
            createResult.fold(
                onSuccess = { savedLocation ->
                    idempotentResult(
                        statusCode = HttpStatusCode.Created,
                        body = savedLocation.toResponseDto(),
                        responseHeaders =
                            mapOf(HttpHeaders.Location to "/api/v1/saved-locations/${savedLocation.id}"),
                    )
                },
                onError = { error ->
                    idempotentProblem(statusCode = error.toHttpStatusCode(), code = error.name)
                },
            )
        }
    }
}

private fun SavedLocationError.toHttpStatusCode() =
    when (this) {
        SavedLocationError.NOT_FOUND -> HttpStatusCode.NotFound
        SavedLocationError.LIMIT_REACHED -> HttpStatusCode.Conflict
    }
