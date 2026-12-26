/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.routing

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.idempotency.idempotent
import com.mozgobolt.core.data.idempotency.idempotentResult
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.JoinedAtIdKeysetCursor
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.pagination.PaginationCursorContext
import com.mozgobolt.core.modules.plugin.AUTH_LIMIT
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.limitedDelete
import com.mozgobolt.core.modules.plugin.limitedPost
import com.mozgobolt.core.modules.plugin.validatedPatch
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.routing.dto.response.idempotentProblem
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.routing.pagination.parseJoinedAtIdPaginationQueryOrRespond
import com.mozgobolt.core.routing.pagination.toPaginatedResponseDto
import com.mozgobolt.core.routing.requireIfMatchVersionOrRespond
import com.mozgobolt.core.routing.setVersionEtag
import com.mozgobolt.core.routing.strongVersionEtag
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.requirePositiveLongParam
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.company.domain.CompanyExportService
import com.mozgobolt.feature.company.domain.CompanyService
import com.mozgobolt.feature.company.routing.dto.request.CreateCompanyRequestDto
import com.mozgobolt.feature.company.routing.dto.request.JoinCompanyRequestDto
import com.mozgobolt.feature.company.routing.dto.request.UpdateCompanyRequestDto
import com.mozgobolt.feature.company.routing.dto.request.toCommand
import com.mozgobolt.feature.company.routing.dto.response.InviteCodeResponseDto
import com.mozgobolt.feature.company.routing.dto.response.toMemberResponseDto
import com.mozgobolt.feature.company.routing.dto.response.toMyCompanyResponseDto
import com.mozgobolt.feature.company.routing.dto.response.toResponseDto
import com.mozgobolt.feature.user.routing.requireVerifiedEmail
import com.mozgobolt.feature.user.routing.vendorOnly
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val INVALID_COMPANY_ID = "INVALID_COMPANY_ID"
private const val INVALID_USER_ID = "INVALID_USER_ID"
private const val SELF_MEMBER_PATH_SEGMENT = "me"
private const val COMPANY_BY_ID_PATH = "/companies/{id}"
private const val COMPANIES_ENDPOINT = "GET /api/v1/companies"
private const val COMPANY_MEMBERS_ENDPOINT = "GET /api/v1/companies/{id}/members"
private const val JOINED_AT_ID_SORT_SPEC = "joinedAt:asc,id:asc"

fun Route.companyRoutes(
    companyService: CompanyService,
    companyExportService: CompanyExportService,
    idempotencyStore: IdempotencyStore,
    paginationCursorCodec: PaginationCursorCodec,
    isUserEmailVerified: suspend (Long) -> Boolean,
) {
    protectedApi {
        vendorOnly {
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before managing companies",
            ) {
                registerCompanyReadRoutes(companyService, paginationCursorCodec)
                registerCompanyExportRoute(companyExportService)
                registerCompanyCreateRoute(companyService, idempotencyStore)
                registerCompanyUpdateRoute(companyService)
                registerInviteCodeRegenerationRoute(companyService, idempotencyStore)
                registerCompanyDeleteRoute(companyService)
                registerCompanyMembershipRoutes(companyService, paginationCursorCodec)
            }
        }
    }

    protectedApi(limitName = AUTH_LIMIT) {
        vendorOnly {
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before joining a company",
            ) {
                registerCompanyJoinRoute(companyService, idempotencyStore)
            }
        }
    }
}

private fun Route.registerCompanyReadRoutes(
    companyService: CompanyService,
    paginationCursorCodec: PaginationCursorCodec,
) {
    get("/companies") {
        val userId = call.currentUserIdOrNull() ?: return@get call.respondUnauthorized()
        val context =
            PaginationCursorContext(
                endpoint = COMPANIES_ENDPOINT,
                principalId = userId,
                scopeKey = "",
                sortSpec = JOINED_AT_ID_SORT_SPEC,
            )
        val query = parseJoinedAtIdPaginationQueryOrRespond(paginationCursorCodec, context) ?: return@get

        val pageResult =
            companyService.listCompaniesForUser(
                userId = userId,
                maxPageSize = query.maxPageSize,
                cursor = query.cursor,
            )
        pageResult.fold(
            onSuccess = { page ->
                val response =
                    page.toPaginatedResponseDto(
                        codec = paginationCursorCodec,
                        context = context,
                        payloadOf = { JoinedAtIdKeysetCursor(it.joinedAt, it.membershipId).toPayload() },
                        mapItem = { it.toMyCompanyResponseDto() },
                    )
                call.respond(HttpStatusCode.OK, response)
            },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }

    get(COMPANY_BY_ID_PATH) {
        val userId = call.currentUserIdOrNull() ?: return@get call.respondUnauthorized()
        val companyId = call.requirePositiveLongParam("id", INVALID_COMPANY_ID) ?: return@get

        companyService.getCompany(userId = userId, companyId = companyId).fold(
            onSuccess = { detail -> respondCompanyDetail(detail) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }

    get("/companies/{id}/invite-code") {
        val adminUserId = call.currentUserIdOrNull() ?: return@get call.respondUnauthorized()
        val companyId = call.requirePositiveLongParam("id", INVALID_COMPANY_ID) ?: return@get

        companyService.getCurrentInviteCode(adminUserId, companyId).fold(
            onSuccess = { inviteCode ->
                call.respond(HttpStatusCode.OK, InviteCodeResponseDto(inviteCode))
            },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerCompanyExportRoute(companyExportService: CompanyExportService) {
    get("/companies/{id}/export") {
        val adminUserId = call.currentUserIdOrNull() ?: return@get call.respondUnauthorized()
        val companyId = call.requirePositiveLongParam("id", INVALID_COMPANY_ID) ?: return@get

        companyExportService.exportCompanyData(adminUserId = adminUserId, companyId = companyId).fold(
            onSuccess = { export -> call.respond(HttpStatusCode.OK, export.toResponseDto()) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerCompanyCreateRoute(
    companyService: CompanyService,
    idempotencyStore: IdempotencyStore,
) {
    validatedPost<CreateCompanyRequestDto>(
        "/companies",
        BodyLimit.TINY,
        RequestTimeout.STANDARD,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()

        // A network retry re-sending the same "create my company" request must not create a
        // second company — same convention as /auth/register.
        idempotent(
            idempotencyStore,
            requestFingerprint = "$userId:${Json.encodeToString(request)}",
            shouldRequireKey = true,
        ) {
            companyService.createCompany(creatorUserId = userId, name = request.name).fold(
                onSuccess = { company ->
                    idempotentResult(
                        statusCode = HttpStatusCode.Created,
                        body = company.toResponseDto(),
                        responseHeaders =
                            mapOf(
                                HttpHeaders.ETag to strongVersionEtag(company.version),
                                HttpHeaders.Location to "/api/v1/companies/${company.id}",
                            ),
                    )
                },
                onError = { error -> idempotentProblem(statusCode = error.toHttpStatusCode(), code = error.name) },
            )
        }
    }
}

@Suppress("SqlInjection")
private fun Route.registerCompanyJoinRoute(
    companyService: CompanyService,
    idempotencyStore: IdempotencyStore,
) {
    validatedPost<JoinCompanyRequestDto>("/companies/join", BodyLimit.TINY, RequestTimeout.STANDARD) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()

        // This is an idempotency namespace, not an SQL query.
        idempotent(idempotencyStore, requestFingerprint = "join-company:$userId:${Json.encodeToString(request)}") {
            companyService.joinCompany(userId = userId, inviteCode = request.inviteCode).fold(
                onSuccess = { company -> idempotentResult(HttpStatusCode.OK, company.toMemberResponseDto()) },
                onError = { error -> idempotentProblem(statusCode = error.toHttpStatusCode(), code = error.name) },
            )
        }
    }
}

private fun Route.registerCompanyUpdateRoute(companyService: CompanyService) {
    validatedPatch<UpdateCompanyRequestDto>(COMPANY_BY_ID_PATH, BodyLimit.TINY, RequestTimeout.STANDARD) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPatch call.respondUnauthorized()
        val companyId = call.requirePositiveLongParam("id", INVALID_COMPANY_ID) ?: return@validatedPatch
        val expectedVersion = call.requireIfMatchVersionOrRespond() ?: return@validatedPatch

        val updateResult =
            companyService.updateCompany(
                request.toCommand(
                    adminUserId = userId,
                    companyId = companyId,
                    expectedVersion = expectedVersion,
                ),
            )
        updateResult.fold(
            onSuccess = { company ->
                call.setVersionEtag(company.version)
                call.respond(HttpStatusCode.OK, company.toResponseDto())
            },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerInviteCodeRegenerationRoute(
    companyService: CompanyService,
    idempotencyStore: IdempotencyStore,
) {
    limitedPost(
        "/companies/{id}/invite-code/regenerate",
        limit = BodyLimit.TINY,
        timeout = RequestTimeout.STANDARD,
    ) {
        val userId = call.currentUserIdOrNull() ?: return@limitedPost call.respondUnauthorized()
        val companyId = call.requirePositiveLongParam("id", INVALID_COMPANY_ID) ?: return@limitedPost
        val accessCheck = companyService.verifyAdminAccess(adminUserId = userId, companyId = companyId)
        if (accessCheck is AppResult.Error) {
            return@limitedPost call.respondProblem(
                status = accessCheck.errorType.toHttpStatusCode(),
                code = accessCheck.errorType.name,
            )
        }

        // A network retry re-sending the same "regenerate my invite code" request must replay the
        // one new code already generated, not silently mint a second one the caller never saw.
        idempotent(idempotencyStore, requestFingerprint = "$userId:$companyId:regenerate-invite-code") {
            companyService.regenerateInviteCode(adminUserId = userId, companyId = companyId).fold(
                onSuccess = { company ->
                    idempotentResult(
                        statusCode = HttpStatusCode.OK,
                        body = company.toResponseDto(),
                        responseHeaders = mapOf(HttpHeaders.ETag to strongVersionEtag(company.version)),
                    )
                },
                onError = { error -> idempotentProblem(statusCode = error.toHttpStatusCode(), code = error.name) },
            )
        }
    }
}

private fun Route.registerCompanyDeleteRoute(companyService: CompanyService) {
    limitedDelete(COMPANY_BY_ID_PATH, limit = BodyLimit.TINY, timeout = RequestTimeout.STANDARD) {
        val userId = call.currentUserIdOrNull() ?: return@limitedDelete call.respondUnauthorized()
        val companyId = call.requirePositiveLongParam("id", INVALID_COMPANY_ID) ?: return@limitedDelete

        companyService.deleteCompany(adminUserId = userId, companyId = companyId).fold(
            onSuccess = { call.respond(HttpStatusCode.NoContent) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerCompanyMembersListRoute(
    companyService: CompanyService,
    paginationCursorCodec: PaginationCursorCodec,
) {
    get("/companies/{id}/members") {
        val userId = call.currentUserIdOrNull() ?: return@get call.respondUnauthorized()
        val companyId = call.requirePositiveLongParam("id", INVALID_COMPANY_ID) ?: return@get
        val context =
            PaginationCursorContext(
                endpoint = COMPANY_MEMBERS_ENDPOINT,
                principalId = userId,
                scopeKey = "companyId=$companyId",
                sortSpec = JOINED_AT_ID_SORT_SPEC,
            )
        val query = parseJoinedAtIdPaginationQueryOrRespond(paginationCursorCodec, context) ?: return@get

        val membersResult =
            companyService.listMembers(
                userId = userId,
                companyId = companyId,
                maxPageSize = query.maxPageSize,
                cursor = query.cursor,
            )
        membersResult.fold(
            onSuccess = { page ->
                val response =
                    page.toPaginatedResponseDto(
                        codec = paginationCursorCodec,
                        context = context,
                        payloadOf = { JoinedAtIdKeysetCursor(it.joinedAt, it.membershipId).toPayload() },
                        mapItem = { it.toResponseDto() },
                    )
                call.respond(HttpStatusCode.OK, response)
            },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerCompanyMembershipRoutes(
    companyService: CompanyService,
    paginationCursorCodec: PaginationCursorCodec,
) {
    registerCompanyMembersListRoute(companyService, paginationCursorCodec)
    limitedPost(
        "/companies/{id}/members/{userId}/promote",
        limit = BodyLimit.TINY,
        timeout = RequestTimeout.STANDARD,
    ) {
        handleRoleChange(companyService, RoleChange.PROMOTE)
    }

    limitedPost(
        "/companies/{id}/members/{userId}/demote",
        limit = BodyLimit.TINY,
        timeout = RequestTimeout.STANDARD,
    ) {
        handleRoleChange(companyService, RoleChange.DEMOTE)
    }

    limitedDelete(
        "/companies/{id}/members/{userId}",
        limit = BodyLimit.TINY,
        timeout = RequestTimeout.STANDARD,
    ) {
        val adminUserId = call.currentUserIdOrNull() ?: return@limitedDelete call.respondUnauthorized()
        val companyId = call.requirePositiveLongParam("id", INVALID_COMPANY_ID) ?: return@limitedDelete
        val targetUserId = call.requirePositiveLongParam("userId", INVALID_USER_ID) ?: return@limitedDelete

        companyService.removeMember(adminUserId = adminUserId, companyId = companyId, targetUserId = targetUserId).fold(
            onSuccess = { call.respond(HttpStatusCode.NoContent) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }

    limitedDelete(
        "/companies/{id}/members/$SELF_MEMBER_PATH_SEGMENT",
        limit = BodyLimit.TINY,
        timeout = RequestTimeout.STANDARD,
    ) {
        val userId = call.currentUserIdOrNull() ?: return@limitedDelete call.respondUnauthorized()
        val companyId = call.requirePositiveLongParam("id", INVALID_COMPANY_ID) ?: return@limitedDelete

        companyService.leaveCompany(userId = userId, companyId = companyId).fold(
            onSuccess = { call.respond(HttpStatusCode.NoContent) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private enum class RoleChange { PROMOTE, DEMOTE }

private suspend fun RoutingContext.handleRoleChange(
    companyService: CompanyService,
    change: RoleChange,
) {
    val adminUserId = call.currentUserIdOrNull() ?: return call.respondUnauthorized()
    val companyId = call.requirePositiveLongParam("id", INVALID_COMPANY_ID) ?: return
    val targetUserId = call.requirePositiveLongParam("userId", INVALID_USER_ID) ?: return

    val result =
        when (change) {
            RoleChange.PROMOTE -> companyService.promoteMember(adminUserId, companyId, targetUserId)
            RoleChange.DEMOTE -> companyService.demoteMember(adminUserId, companyId, targetUserId)
        }
    result.fold(
        onSuccess = { call.respond(HttpStatusCode.NoContent) },
        onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
    )
}
