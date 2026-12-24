/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.idempotency.idempotent
import com.mozgobolt.core.data.idempotency.idempotentResult
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.pagination.PaginationCursorContext
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.UPLOAD_BYTES_LIMIT
import com.mozgobolt.core.modules.plugin.UPLOAD_KIB_MAX_PER_WINDOW
import com.mozgobolt.core.modules.plugin.UPLOAD_KIB_WINDOW
import com.mozgobolt.core.modules.plugin.UPLOAD_LIMIT
import com.mozgobolt.core.modules.plugin.WeightedRateLimitPolicy
import com.mozgobolt.core.modules.plugin.bytesToRateLimitKib
import com.mozgobolt.core.modules.plugin.consumeWeightedRateLimit
import com.mozgobolt.core.modules.plugin.limitedFileUploadPost
import com.mozgobolt.core.modules.plugin.limitedPost
import com.mozgobolt.core.modules.plugin.readFileSizeBytes
import com.mozgobolt.core.modules.plugin.validatedPatch
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.routing.dto.response.idempotentProblem
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.routing.matchesIfNoneMatch
import com.mozgobolt.core.routing.pagination.parseIdPaginationQueryOrRespond
import com.mozgobolt.core.routing.pagination.toPaginatedResponseDto
import com.mozgobolt.core.routing.requireIfMatchVersionOrRespond
import com.mozgobolt.core.routing.respondNotModifiedWithEtag
import com.mozgobolt.core.routing.setVersionEtag
import com.mozgobolt.core.routing.strongVersionEtag
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.user.domain.UserService
import com.mozgobolt.feature.user.routing.anyAuthenticatedRole
import com.mozgobolt.feature.user.routing.requireVerifiedEmail
import com.mozgobolt.feature.user.routing.vendorOnly
import com.mozgobolt.feature.vehicle.domain.VehicleService
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.routing.dto.request.CreateVehicleRequestDto
import com.mozgobolt.feature.vehicle.routing.dto.request.UpdateVehicleRequestDto
import com.mozgobolt.feature.vehicle.routing.dto.request.toDomain
import com.mozgobolt.feature.vehicle.routing.dto.response.toResponseDto
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import kotlinx.serialization.json.Json
import java.nio.file.Path

private const val INVALID_COMPANY_ID = "INVALID_COMPANY_ID"
private const val INVALID_VEHICLE_ID = "INVALID_VEHICLE_ID"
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
)

fun Route.vehicleRoutes(dependencies: VehicleRouteDependencies) {
    val vehicleService = dependencies.vehicleService
    val vehicleAssignmentService = dependencies.vehicleAssignmentService
    val userService = dependencies.userService
    val idempotencyStore = dependencies.idempotencyStore
    val isUserEmailVerified = dependencies.isUserEmailVerified
    val paginationCursorCodec = dependencies.paginationCursorCodec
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
            // Deliberately not company/membership-scoped: any authenticated user viewing a vehicle on
            // the live map can fetch its details and picture.
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before viewing vehicles",
            ) {
                get("/vehicles/{id}") { handleGetVehicle(vehicleService, vehicleAssignmentService, userService) }
                get("/vehicles/{id}/picture") { handleGetVehiclePicture(vehicleService) }
            }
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
                    "/companies/{companyId}/vehicles/{id}/picture",
                    BodyLimit.LARGE,
                    timeout = RequestTimeout.UPLOAD,
                ) { file ->
                    handleUploadVehiclePicture(vehicleService, file)
                }
            }
        }
    }
}

private fun Route.registerCreateVehicleRoute(
    vehicleService: VehicleService,
    idempotencyStore: IdempotencyStore,
) {
    validatedPost<CreateVehicleRequestDto>(
        "/companies/{id}/vehicles",
        BodyLimit.TINY,
        RequestTimeout.STANDARD,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()
        val companyId =
            call.parameters["id"]?.toLongOrNull()
                ?: return@validatedPost call.respondProblem(
                    status = HttpStatusCode.BadRequest,
                    code = INVALID_COMPANY_ID,
                )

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
        "/companies/{companyId}/vehicles/{id}",
        BodyLimit.TINY,
        RequestTimeout.STANDARD,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPatch call.respondUnauthorized()
        val companyId =
            call.parameters[PARAM_COMPANY_ID]?.toLongOrNull()
                ?: return@validatedPatch call.respondProblem(
                    status = HttpStatusCode.BadRequest,
                    code = INVALID_COMPANY_ID,
                )
        val vehicleId =
            call.parameters["id"]?.toLongOrNull()
                ?: return@validatedPatch call.respondProblem(
                    status = HttpStatusCode.BadRequest,
                    code = INVALID_VEHICLE_ID,
                )
        val expectedVersion = call.requireIfMatchVersionOrRespond() ?: return@validatedPatch

        val updateResult =
            vehicleService.updateVehicle(
                adminUserId = userId,
                companyId = companyId,
                vehicleId = vehicleId,
                update = request.toDomain(),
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
        "/companies/{companyId}/vehicles/{id}/archive",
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
        val companyId =
            call.parameters["id"]?.toLongOrNull()
                ?: return@get call.respondProblem(status = HttpStatusCode.BadRequest, code = INVALID_COMPANY_ID)
        val context =
            PaginationCursorContext(
                endpoint = COMPANY_VEHICLES_ENDPOINT,
                principalId = userId,
                scopeKey = "companyId=$companyId",
                sortSpec = COMPANY_VEHICLES_SORT_SPEC,
            )
        val query = parseIdPaginationQueryOrRespond(paginationCursorCodec, context) ?: return@get

        val vehiclesResult =
            vehicleService.listCompanyVehicles(
                userId = userId,
                companyId = companyId,
                maxPageSize = query.maxPageSize,
                cursor = query.cursor,
            )
        vehiclesResult.fold(
            onSuccess = { page ->
                val response =
                    page.toPaginatedResponseDto(
                        codec = paginationCursorCodec,
                        context = context,
                        payloadOf = { IdKeysetCursor(it.id).toPayload() },
                        mapItem = { vehicle ->
                            vehicle.toCompanyResponseDtoWithDriverInfo(
                                vehicleAssignmentService,
                                userService,
                            )
                        },
                    )
                call.respond(HttpStatusCode.OK, response)
            },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private suspend fun RoutingContext.handleUploadVehiclePicture(
    vehicleService: VehicleService,
    file: Path,
) {
    val userId = call.currentUserIdOrNull() ?: return call.respondUnauthorized()
    val companyId =
        call.parameters[PARAM_COMPANY_ID]?.toLongOrNull()
            ?: return call.respondProblem(status = HttpStatusCode.BadRequest, code = INVALID_COMPANY_ID)
    val vehicleId =
        call.parameters["id"]?.toLongOrNull()
            ?: return call.respondProblem(status = HttpStatusCode.BadRequest, code = INVALID_VEHICLE_ID)
    val uploadBudget =
        WeightedRateLimitPolicy(
            bucket = UPLOAD_BYTES_LIMIT,
            limit = UPLOAD_KIB_MAX_PER_WINDOW,
            window = UPLOAD_KIB_WINDOW,
        )
    val fileSizeBytes = readFileSizeBytes(file)
    if (!consumeWeightedRateLimit(call, uploadBudget, weight = bytesToRateLimitKib(fileSizeBytes))) {
        return
    }

    val uploadResult =
        vehicleService.uploadVehiclePicture(
            adminUserId = userId,
            companyId = companyId,
            vehicleId = vehicleId,
            file = file,
        )
    uploadResult.fold(
        onSuccess = { vehicle ->
            call.setVersionEtag(vehicle.version)
            call.respond(HttpStatusCode.OK, vehicle.toResponseDto())
        },
        onError = { error -> call.respondVehicleError(error) },
    )
}

private suspend fun RoutingContext.handleGetVehicle(
    vehicleService: VehicleService,
    vehicleAssignmentService: VehicleAssignmentService,
    userService: UserService,
) {
    val userId = call.currentUserIdOrNull() ?: return call.respondUnauthorized()
    val vehicleId =
        call.parameters["id"]?.toLongOrNull()
            ?: return call.respondProblem(status = HttpStatusCode.BadRequest, code = INVALID_VEHICLE_ID)

    vehicleService.findVehicleForViewer(userId, vehicleId).fold(
        onSuccess = { vehicle ->
            call.setVersionEtag(vehicle.version)
            call.respond(
                HttpStatusCode.OK,
                vehicle.toResponseDtoWithDriverInfo(vehicleAssignmentService, userService),
            )
        },
        onError = { error -> call.respondVehicleError(error) },
    )
}

private suspend fun RoutingContext.handleGetVehiclePicture(vehicleService: VehicleService) {
    val userId = call.currentUserIdOrNull() ?: return call.respondUnauthorized()
    val vehicleId =
        call.parameters["id"]?.toLongOrNull()
            ?: return call.respondProblem(status = HttpStatusCode.BadRequest, code = INVALID_VEHICLE_ID)

    vehicleService.getVehiclePictureForViewer(userId, vehicleId).fold(
        onSuccess = { picture ->
            call.response.header(HttpHeaders.CacheControl, "private, no-cache")
            if (call.matchesIfNoneMatch(picture.version)) {
                call.respondNotModifiedWithEtag(picture.version)
                return@fold
            }
            call.setVersionEtag(picture.version)
            call.response.header(
                HttpHeaders.ContentDisposition,
                ContentDisposition.Attachment
                    .withParameter(ContentDisposition.Parameters.FileName, "vehicle-$vehicleId.jpg")
                    .toString(),
            )
            call.respondBytes(picture.bytes, ContentType.Image.JPEG)
        },
        onError = { error -> call.respondVehicleError(error) },
    )
}

private suspend fun RoutingContext.handleArchiveVehicle(vehicleService: VehicleService) {
    val userId = call.currentUserIdOrNull() ?: return call.respondUnauthorized()
    val companyId =
        call.parameters[PARAM_COMPANY_ID]?.toLongOrNull()
            ?: return call.respondProblem(status = HttpStatusCode.BadRequest, code = INVALID_COMPANY_ID)
    val vehicleId =
        call.parameters["id"]?.toLongOrNull()
            ?: return call.respondProblem(status = HttpStatusCode.BadRequest, code = INVALID_VEHICLE_ID)

    vehicleService.archiveVehicle(adminUserId = userId, companyId = companyId, vehicleId = vehicleId).fold(
        onSuccess = { call.respond(HttpStatusCode.NoContent) },
        onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
    )
}

@Suppress("SuspendFunWithCoroutineScopeReceiver")
private suspend fun ApplicationCall.respondVehicleError(error: VehicleError) {
    if (error == VehicleError.VIRUS_SCANNER_UNAVAILABLE) {
        response.headers.append(HttpHeaders.RetryAfter, "5")
    }
    respondProblem(status = error.toHttpStatusCode(), code = error.name)
}

private fun VehicleError.toHttpStatusCode() =
    when (this) {
        VehicleError.NOT_A_MEMBER -> HttpStatusCode.Forbidden
        VehicleError.NOT_ADMIN -> HttpStatusCode.Forbidden
        VehicleError.VEHICLE_NOT_FOUND -> HttpStatusCode.NotFound
        VehicleError.INVALID_LICENSE_PLATE -> HttpStatusCode.BadRequest
        VehicleError.LICENSE_PLATE_TAKEN -> HttpStatusCode.Conflict
        VehicleError.INVALID_IMAGE -> HttpStatusCode.BadRequest
        VehicleError.VIRUS_SCANNER_UNAVAILABLE -> HttpStatusCode.ServiceUnavailable
        VehicleError.PRECONDITION_FAILED -> HttpStatusCode.PreconditionFailed
    }
