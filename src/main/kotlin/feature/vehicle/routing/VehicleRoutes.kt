/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.idempotency.idempotent
import com.mozgobolt.core.data.idempotency.idempotentResult
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.pagination.PaginationCursorContext
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.validation.ValidationIssue
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.UPLOAD_LIMIT
import com.mozgobolt.core.modules.plugin.limitedFileUploadPost
import com.mozgobolt.core.modules.plugin.limitedPost
import com.mozgobolt.core.modules.plugin.validatedPatch
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.routing.dto.response.ProblemFieldError
import com.mozgobolt.core.routing.dto.response.idempotentProblem
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.routing.pagination.parseIdPaginationQueryOrRespond
import com.mozgobolt.core.routing.pagination.toPaginatedResponseDto
import com.mozgobolt.core.routing.requireIfMatchVersionOrRespond
import com.mozgobolt.core.routing.setVersionEtag
import com.mozgobolt.core.routing.strongVersionEtag
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.requirePositiveLongParam
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.user.domain.UserService
import com.mozgobolt.feature.user.routing.anyAuthenticatedRole
import com.mozgobolt.feature.user.routing.requireVerifiedEmail
import com.mozgobolt.feature.user.routing.vendorOnly
import com.mozgobolt.feature.vehicle.domain.LiveVehicleQueryService
import com.mozgobolt.feature.vehicle.domain.VehicleService
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.validateVehiclePictureSelfRouteIssue
import com.mozgobolt.feature.vehicle.routing.dto.request.CreateVehicleRequestDto
import com.mozgobolt.feature.vehicle.routing.dto.request.UpdateVehicleRequestDto
import com.mozgobolt.feature.vehicle.routing.dto.request.toDomain
import com.mozgobolt.feature.vehicle.routing.dto.response.toResponseDto
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import kotlinx.serialization.json.Json

private const val INVALID_COMPANY_ID = "INVALID_COMPANY_ID"
private const val INVALID_VEHICLE_ID = "INVALID_VEHICLE_ID"
private const val VALIDATION_FAILED_CODE = "VALIDATION_FAILED"
private const val PARAM_COMPANY_ID = "companyId"
private const val COMPANY_VEHICLES_ENDPOINT = "GET /api/v1/companies/{id}/vehicles"
private const val COMPANY_VEHICLES_SORT_SPEC = "id:asc"

/** Dependencies required to register the vehicle HTTP routes. */
data class VehicleRouteDependencies(
    val vehicleService: VehicleService,
    val vehicleAssignmentService: VehicleAssignmentService,
    val userService: UserService,
    val idempotencyStore: IdempotencyStore,
    val isUserEmailVerified: suspend (Long) -> Boolean,
    val paginationCursorCodec: PaginationCursorCodec,
    val liveVehicleAliasCodec: LiveVehicleAliasCodec = LiveVehicleAliasCodec.ephemeralFallback(),
    val liveVehicleQueryService: LiveVehicleQueryService =
        vehicleService as? LiveVehicleQueryService
            ?: error("LiveVehicleQueryService dependency is required"),
)

fun Route.vehicleRoutes(dependencies: VehicleRouteDependencies) {
    val vehicleService = dependencies.vehicleService
    val liveVehicleQueryService = dependencies.liveVehicleQueryService
    val vehicleAssignmentService = dependencies.vehicleAssignmentService
    val userService = dependencies.userService
    val idempotencyStore = dependencies.idempotencyStore
    val isUserEmailVerified = dependencies.isUserEmailVerified
    val paginationCursorCodec = dependencies.paginationCursorCodec
    val liveVehicleAliasCodec = dependencies.liveVehicleAliasCodec
    protectedApi {
        vendorOnly {
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before managing vehicles",
            ) {
                registerCreateVehicleRoute(vehicleService, idempotencyStore)
                registerUpdateVehicleRoute(vehicleService)
                registerArchiveVehicleRoute(vehicleService)
                registerCompanyVehicleListRoute(
                    vehicleService = vehicleService,
                    vehicleAssignmentService = vehicleAssignmentService,
                    userService = userService,
                    paginationCursorCodec = paginationCursorCodec,
                )
            }
        }

        anyAuthenticatedRole {
            registerViewerVehicleRoutes(dependencies)
        }
    }

    // A stricter rate limit than the rest of this feature, matching this codebase's established
    // convention for file uploads (UPLOAD_LIMIT, 10/min).
    protectedApi(limitName = UPLOAD_LIMIT) {
        vendorOnly {
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before uploading vehicle pictures",
            ) {
                limitedFileUploadPost(
                    path = "/companies/{companyId}/vehicles/{id}/picture",
                    limit = BodyLimit.LARGE,
                    timeout = RequestTimeout.UPLOAD,
                    preCheck = { preCheckUploadVehiclePicture(vehicleService) },
                ) { file ->
                    handleUploadVehiclePicture(vehicleService, file)
                }
            }
        }
    }
}

private fun Route.registerViewerVehicleRoutes(dependencies: VehicleRouteDependencies) {
    val vehicleService = dependencies.vehicleService
    val liveVehicleQueryService = dependencies.liveVehicleQueryService
    val vehicleAssignmentService = dependencies.vehicleAssignmentService
    val userService = dependencies.userService
    val isUserEmailVerified = dependencies.isUserEmailVerified
    val liveVehicleAliasCodec = dependencies.liveVehicleAliasCodec
    // Numeric vehicle routes are restricted to same-company members; buyers use the rotating
    // /live-vehicles/{vehicleAlias} endpoints instead.
    requireVerifiedEmail(
        isUserEmailVerified = isUserEmailVerified,
        message = "Verify your email address before viewing vehicles",
    ) {
        get("/vehicles/{id}") { handleGetVehicle(vehicleService, vehicleAssignmentService, userService) }
        get("/vehicles/{id}/picture") { handleGetVehiclePicture(vehicleService) }
        get("/live-vehicles/{vehicleAlias}") {
            handleGetLiveVehicle(liveVehicleQueryService, userService, liveVehicleAliasCodec)
        }
        get("/live-vehicles/{vehicleAlias}/picture") {
            handleGetLiveVehiclePicture(liveVehicleQueryService, liveVehicleAliasCodec)
        }
    }
}

private fun Route.registerCreateVehicleRoute(
    vehicleService: VehicleService,
    idempotencyStore: IdempotencyStore,
) {
    validatedPost<CreateVehicleRequestDto>(
        path = "/companies/{id}/vehicles",
        limit = BodyLimit.TINY,
        timeout = RequestTimeout.STANDARD,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()
        val companyId = call.requirePositiveLongParam("id", INVALID_COMPANY_ID) ?: return@validatedPost
        val accessCheck = vehicleService.verifyAdminAccess(adminUserId = userId, companyId = companyId)
        if (accessCheck is AppResult.Error) {
            return@validatedPost respondVehicleError(call, accessCheck.errorType)
        }

        // A network retry re-sending the same "add this vehicle" request must not create a
        // second vehicle with the same label.
        idempotent(
            idempotencyStore,
            requestFingerprint = "$userId:$companyId:${Json.encodeToString(request)}",
            shouldRequireKey = true,
        ) {
            val createResult =
                vehicleService.createVehicle(
                    adminUserId = userId,
                    companyId = companyId,
                    label = request.label,
                    licensePlate = request.licensePlate,
                    pictureUrl = request.pictureUrl,
                )
            createResult.fold(
                onSuccess = { vehicle ->
                    idempotentResult(
                        statusCode = HttpStatusCode.Created,
                        body = vehicle.toResponseDto(),
                        responseHeaders =
                            mapOf(
                                HttpHeaders.ETag to strongVersionEtag(vehicle.version),
                                HttpHeaders.Location to "/api/v1/vehicles/${vehicle.id}",
                            ),
                    )
                },
                onError = { error -> idempotentProblem(statusCode = error.toHttpStatusCode(), code = error.name) },
            )
        }
    }
}

private fun Route.registerUpdateVehicleRoute(vehicleService: VehicleService) {
    validatedPatch<UpdateVehicleRequestDto>(
        path = "/companies/{companyId}/vehicles/{id}",
        limit = BodyLimit.TINY,
        timeout = RequestTimeout.STANDARD,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPatch call.respondUnauthorized()
        val companyId = call.requirePositiveLongParam(PARAM_COMPANY_ID, INVALID_COMPANY_ID) ?: return@validatedPatch
        val vehicleId = call.requirePositiveLongParam("id", INVALID_VEHICLE_ID) ?: return@validatedPatch
        val domainUpdate = request.toDomain()
        val pictureUrlValue = domainUpdate.pictureUrl as? PatchField.Value
        val pictureIssue =
            pictureUrlValue?.let { field ->
                validateVehiclePictureSelfRouteIssue(
                    pictureUrl = field.value,
                    vehicleId = vehicleId,
                )
            }
        if (pictureIssue != null) {
            return@validatedPatch respondPictureValidationIssue(call, pictureIssue)
        }
        val expectedVersion = call.requireIfMatchVersionOrRespond() ?: return@validatedPatch

        val updateResult =
            vehicleService.updateVehicle(
                adminUserId = userId,
                companyId = companyId,
                vehicleId = vehicleId,
                update = domainUpdate,
                expectedVersion = expectedVersion,
            )
        updateResult.fold(
            onSuccess = { vehicle ->
                call.setVersionEtag(vehicle.version)
                call.respond(HttpStatusCode.OK, vehicle.toResponseDto())
            },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerArchiveVehicleRoute(vehicleService: VehicleService) {
    // No idempotent{} wrapper: archiving is already naturally idempotent at the service layer
    // (an already-archived vehicle short-circuits to Success), the same reasoning already
    // applied to company member promote/demote.
    limitedPost(
        path = "/companies/{companyId}/vehicles/{id}/archive",
        limit = BodyLimit.TINY,
        timeout = RequestTimeout.STANDARD,
    ) {
        handleArchiveVehicle(vehicleService)
    }
}

private fun Route.registerCompanyVehicleListRoute(
    vehicleService: VehicleService,
    vehicleAssignmentService: VehicleAssignmentService,
    userService: UserService,
    paginationCursorCodec: PaginationCursorCodec,
) {
    get("/companies/{id}/vehicles") {
        val userId = call.currentUserIdOrNull() ?: return@get call.respondUnauthorized()
        val companyId = call.requirePositiveLongParam("id", INVALID_COMPANY_ID) ?: return@get
        val context =
            PaginationCursorContext(
                endpoint = COMPANY_VEHICLES_ENDPOINT,
                principalId = userId,
                scopeKey = "companyId=$companyId",
                sortSpec = COMPANY_VEHICLES_SORT_SPEC,
            )
        val query = parseIdPaginationQueryOrRespond(paginationCursorCodec, context) ?: return@get

        val vehiclesResult =
            vehicleService.listCompanyVehiclesWithRole(
                userId = userId,
                companyId = companyId,
                maxPageSize = query.maxPageSize,
                cursor = query.cursor,
            )
        vehiclesResult.fold(
            onSuccess = { page ->
                val driverMaps =
                    page.vehicles.items.loadCompanyVehicleDriverMaps(
                        vehicleAssignmentService = vehicleAssignmentService,
                        userService = userService,
                        viewerUserId = userId,
                        callerRole = page.callerRole,
                    )
                val response =
                    page.vehicles.toPaginatedResponseDto(
                        codec = paginationCursorCodec,
                        context = context,
                        payloadOf = { IdKeysetCursor(it.id).toPayload() },
                        mapItem = { vehicle ->
                            vehicle.toCompanyResponseDto(
                                driverMaps = driverMaps,
                                viewerUserId = userId,
                                callerRole = page.callerRole,
                            )
                        },
                    )
                call.respond(HttpStatusCode.OK, response)
            },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private suspend fun RoutingContext.handleGetVehicle(
    vehicleService: VehicleService,
    vehicleAssignmentService: VehicleAssignmentService,
    userService: UserService,
) {
    val userId = call.currentUserIdOrNull() ?: return call.respondUnauthorized()
    val vehicleId = call.requirePositiveLongParam("id", INVALID_VEHICLE_ID) ?: return

    vehicleService.findVehicleForViewer(userId, vehicleId).fold(
        onSuccess = { vehicle ->
            val callerRole = vehicleService.findCallerCompanyRole(userId, vehicle.companyId)
            call.setVersionEtag(vehicle.version)
            call.respond(
                HttpStatusCode.OK,
                vehicle.toResponseDtoWithDriverInfo(
                    vehicleAssignmentService = vehicleAssignmentService,
                    userService = userService,
                    viewerUserId = userId,
                    callerRole = callerRole,
                ),
            )
        },
        onError = { error -> respondVehicleError(call, error) },
    )
}

private suspend fun RoutingContext.handleGetLiveVehicle(
    liveVehicleQueryService: LiveVehicleQueryService,
    userService: UserService,
    liveVehicleAliasCodec: LiveVehicleAliasCodec,
) {
    call.currentUserIdOrNull() ?: return call.respondUnauthorized()
    val alias = call.parameters["vehicleAlias"]?.trim().orEmpty()
    if (!LIVE_VEHICLE_ALIAS_PATTERN.matches(alias)) {
        return respondVehicleError(call, VehicleError.VEHICLE_NOT_FOUND)
    }

    liveVehicleQueryService.findLiveVehicleByAlias(alias, liveVehicleAliasCodec).fold(
        onSuccess = { details ->
            call.respond(
                HttpStatusCode.OK,
                details.toBuyerLiveResponseDtoWithDriverInfo(alias, userService),
            )
        },
        onError = { error -> respondVehicleError(call, error) },
    )
}

private suspend fun RoutingContext.handleArchiveVehicle(vehicleService: VehicleService) {
    val userId = call.currentUserIdOrNull() ?: return call.respondUnauthorized()
    val companyId = call.requirePositiveLongParam(PARAM_COMPANY_ID, INVALID_COMPANY_ID) ?: return
    val vehicleId = call.requirePositiveLongParam("id", INVALID_VEHICLE_ID) ?: return

    vehicleService.archiveVehicle(adminUserId = userId, companyId = companyId, vehicleId = vehicleId).fold(
        onSuccess = { call.respond(HttpStatusCode.NoContent) },
        onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
    )
}

private suspend fun respondPictureValidationIssue(
    call: ApplicationCall,
    issue: ValidationIssue,
) {
    call.respondProblem(
        status = HttpStatusCode.BadRequest,
        code = VALIDATION_FAILED_CODE,
        detail = "Request validation failed",
        errors =
            listOf(
                ProblemFieldError(
                    pointer = issue.pointer,
                    code = issue.code,
                    detail = issue.detail,
                ),
            ),
    )
}
