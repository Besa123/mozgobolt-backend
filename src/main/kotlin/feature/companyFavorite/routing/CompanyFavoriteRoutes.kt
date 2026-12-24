/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.companyFavorite.routing

import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.pagination.PaginationCursorContext
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.limitedDelete
import com.mozgobolt.core.modules.plugin.limitedPost
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.routing.pagination.parseIdPaginationQueryOrRespond
import com.mozgobolt.core.routing.pagination.toPaginatedResponseDto
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.companyFavorite.domain.CompanyFavoriteService
import com.mozgobolt.feature.companyFavorite.domain.model.CompanyFavoriteError
import com.mozgobolt.feature.companyFavorite.routing.dto.response.toResponseDto
import com.mozgobolt.feature.user.routing.anyAuthenticatedRole
import com.mozgobolt.feature.user.routing.requireVerifiedEmail
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

private const val INVALID_COMPANY_ID = "INVALID_COMPANY_ID"
private const val FAVORITES_ENDPOINT = "GET /api/v1/favorites"
private const val FAVORITES_SORT_SPEC = "companyId:asc"

/**
 * Company-level favorites only, deliberately — a buyer favoriting a specific vehicle wouldn't
 * make sense (a different vehicle from the same company being nearby is just as relevant to
 * them), a decision made explicitly during design, not an oversight. No role restriction beyond
 * authentication: a vendor favoriting a company isn't harmful, just not the primary use case.
 */
fun Route.companyFavoriteRoutes(
    companyFavoriteService: CompanyFavoriteService,
    paginationCursorCodec: PaginationCursorCodec,
    isUserEmailVerified: suspend (Long) -> Boolean,
) {
    protectedApi {
        anyAuthenticatedRole {
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before managing favorite companies",
            ) {
                registerFavoriteCompanyRoutes(companyFavoriteService)
                registerListFavoritesRoute(companyFavoriteService, paginationCursorCodec)
            }
        }
    }
}

private fun Route.registerFavoriteCompanyRoutes(companyFavoriteService: CompanyFavoriteService) {
    limitedPost("/companies/{id}/favorite", limit = BodyLimit.TINY, timeout = RequestTimeout.STANDARD) {
        val userId = call.currentUserIdOrNull() ?: return@limitedPost call.respondUnauthorized()
        val companyId =
            call.parameters["id"]?.toLongOrNull()
                ?: return@limitedPost call.respondProblem(
                    status = HttpStatusCode.BadRequest,
                    code = INVALID_COMPANY_ID,
                )

        companyFavoriteService.favoriteCompany(userId, companyId).fold(
            onSuccess = { call.respond(HttpStatusCode.NoContent) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }

    limitedDelete("/companies/{id}/favorite", limit = BodyLimit.TINY, timeout = RequestTimeout.FAST) {
        val userId = call.currentUserIdOrNull() ?: return@limitedDelete call.respondUnauthorized()
        val companyId =
            call.parameters["id"]?.toLongOrNull()
                ?: return@limitedDelete call.respondProblem(
                    status = HttpStatusCode.BadRequest,
                    code = INVALID_COMPANY_ID,
                )

        companyFavoriteService.unfavoriteCompany(userId, companyId).fold(
            onSuccess = { call.respond(HttpStatusCode.NoContent) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerListFavoritesRoute(
    companyFavoriteService: CompanyFavoriteService,
    paginationCursorCodec: PaginationCursorCodec,
) {
    get("/favorites") {
        val userId = call.currentUserIdOrNull() ?: return@get call.respondUnauthorized()
        val context =
            PaginationCursorContext(
                endpoint = FAVORITES_ENDPOINT,
                principalId = userId,
                scopeKey = "",
                sortSpec = FAVORITES_SORT_SPEC,
            )
        val query = parseIdPaginationQueryOrRespond(paginationCursorCodec, context) ?: return@get

        val page =
            companyFavoriteService.listFavorites(
                userId = userId,
                maxPageSize = query.maxPageSize,
                cursor = query.cursor,
            )
        val response =
            page.toPaginatedResponseDto(
                codec = paginationCursorCodec,
                context = context,
                payloadOf = { IdKeysetCursor(it.companyId).toPayload() },
                mapItem = { it.toResponseDto() },
            )
        call.respond(HttpStatusCode.OK, response)
    }
}

private fun CompanyFavoriteError.toHttpStatusCode() =
    when (this) {
        CompanyFavoriteError.COMPANY_NOT_FOUND -> HttpStatusCode.NotFound
    }
