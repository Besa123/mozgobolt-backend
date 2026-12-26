/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.routing

import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.limitedDelete
import com.mozgobolt.core.modules.plugin.limitedPost
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.currentTokenFamilyIdOrNull
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.requirePositiveLongParam
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.user.routing.requireVerifiedEmail
import com.mozgobolt.feature.user.routing.vendorOnly
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleShiftPauseService
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import com.mozgobolt.feature.vehicleAssignment.routing.dto.request.LinkVehicleRequestDto
import com.mozgobolt.feature.vehicleAssignment.routing.dto.response.CurrentVendorAssignmentResponseDto
import com.mozgobolt.feature.vehicleAssignment.routing.dto.response.toResponseDto
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

private const val INVALID_VEHICLE_ID = "INVALID_VEHICLE_ID"
private const val INVALID_ASSIGNMENT_ID = "INVALID_ASSIGNMENT_ID"

fun Route.vehicleAssignmentRoutes(
    vehicleAssignmentService: VehicleAssignmentService,
    isUserEmailVerified: suspend (Long) -> Boolean,
    vehicleShiftPauseService: VehicleShiftPauseService =
        vehicleAssignmentService as? VehicleShiftPauseService
            ?: error("VehicleShiftPauseService dependency is required"),
) {
    protectedApi {
        vendorOnly {
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before managing vehicle shifts",
            ) {
                registerCurrentAssignmentRoute(vehicleAssignmentService)
                registerPauseAssignmentRoute(vehicleShiftPauseService)
                registerResumeAssignmentRoute(vehicleShiftPauseService)
                registerLinkVehicleRoute(vehicleAssignmentService)
                registerUnlinkVehicleRoute(vehicleAssignmentService)
                registerEndActiveAssignmentRoute(vehicleAssignmentService)
                registerDeleteAssignmentLocationHistoryRoute(vehicleShiftPauseService)
            }
        }
    }
}

private fun Route.registerCurrentAssignmentRoute(service: VehicleAssignmentService) {
    get("/vehicles/assignments/me") {
        val userId = call.currentUserIdOrNull() ?: return@get call.respondUnauthorized()
        val sessionFamilyId = call.currentTokenFamilyIdOrNull() ?: return@get call.respondUnauthorized()

        val activeAssignment = service.findActiveDetailsForVendor(userId, sessionFamilyId)
        call.respond(
            HttpStatusCode.OK,
            CurrentVendorAssignmentResponseDto(activeAssignment = activeAssignment?.toResponseDto()),
        )
    }
}

private fun Route.registerPauseAssignmentRoute(service: VehicleShiftPauseService) {
    limitedPost("/vehicles/assignments/me/pause", limit = BodyLimit.TINY, timeout = RequestTimeout.STANDARD) {
        val userId = call.currentUserIdOrNull() ?: return@limitedPost call.respondUnauthorized()

        service.pauseActiveAssignment(vendorUserId = userId).fold(
            onSuccess = { assignment -> call.respond(HttpStatusCode.OK, assignment.toResponseDto()) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerResumeAssignmentRoute(service: VehicleShiftPauseService) {
    limitedPost("/vehicles/assignments/me/resume", limit = BodyLimit.TINY, timeout = RequestTimeout.STANDARD) {
        val userId = call.currentUserIdOrNull() ?: return@limitedPost call.respondUnauthorized()

        service.resumeActiveAssignment(vendorUserId = userId).fold(
            onSuccess = { assignment -> call.respond(HttpStatusCode.OK, assignment.toResponseDto()) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerLinkVehicleRoute(service: VehicleAssignmentService) {
    validatedPost<LinkVehicleRequestDto>(
        "/vehicles/{id}/link",
        BodyLimit.TINY,
        RequestTimeout.STANDARD,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()
        val sessionFamilyId = call.currentTokenFamilyIdOrNull() ?: return@validatedPost call.respondUnauthorized()
        val vehicleId = call.requirePositiveLongParam("id", INVALID_VEHICLE_ID) ?: return@validatedPost
        val actorCapacity = DriverActorCapacity.valueOf(request.actorCapacity)

        val linkResult =
            service.link(
                vendorUserId = userId,
                vehicleId = vehicleId,
                sessionFamilyId = sessionFamilyId,
                shareLocationWithCustomers = request.shareLocationWithCustomers,
                expectedCurrentAssignmentId = request.expectedCurrentAssignmentId,
                actorCapacity = actorCapacity,
                driverContactSharingEnabled = request.driverContactSharingEnabled,
            )
        linkResult.fold(
            onSuccess = { assignment -> call.respond(HttpStatusCode.OK, assignment.toResponseDto()) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerUnlinkVehicleRoute(service: VehicleAssignmentService) {
    limitedPost("/vehicles/{id}/unlink", limit = BodyLimit.TINY, timeout = RequestTimeout.STANDARD) {
        val userId = call.currentUserIdOrNull() ?: return@limitedPost call.respondUnauthorized()
        val vehicleId = call.requirePositiveLongParam("id", INVALID_VEHICLE_ID) ?: return@limitedPost

        service.unlink(vendorUserId = userId, vehicleId = vehicleId).fold(
            onSuccess = { call.respond(HttpStatusCode.NoContent) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerEndActiveAssignmentRoute(service: VehicleAssignmentService) {
    limitedPost("/vehicles/{id}/assignments/end-active", limit = BodyLimit.TINY, timeout = RequestTimeout.STANDARD) {
        val adminUserId = call.currentUserIdOrNull() ?: return@limitedPost call.respondUnauthorized()
        val vehicleId = call.requirePositiveLongParam("id", INVALID_VEHICLE_ID) ?: return@limitedPost

        service.endActiveAssignment(adminUserId = adminUserId, vehicleId = vehicleId).fold(
            onSuccess = { call.respond(HttpStatusCode.NoContent) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerDeleteAssignmentLocationHistoryRoute(service: VehicleShiftPauseService) {
    limitedDelete(
        "/vehicles/assignments/{id}/location-history",
        limit = BodyLimit.TINY,
        timeout = RequestTimeout.STANDARD,
    ) {
        val userId = call.currentUserIdOrNull() ?: return@limitedDelete call.respondUnauthorized()
        val assignmentId = call.requirePositiveLongParam("id", INVALID_ASSIGNMENT_ID) ?: return@limitedDelete

        service.deleteLocationHistory(vendorUserId = userId, assignmentId = assignmentId).fold(
            onSuccess = { call.respond(HttpStatusCode.NoContent) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun VehicleAssignmentError.toHttpStatusCode() =
    when (this) {
        VehicleAssignmentError.VEHICLE_NOT_FOUND,
        VehicleAssignmentError.ASSIGNMENT_NOT_FOUND,
        -> HttpStatusCode.NotFound

        VehicleAssignmentError.FORBIDDEN -> HttpStatusCode.Forbidden

        VehicleAssignmentError.VEHICLE_ALREADY_ASSIGNED -> HttpStatusCode.Conflict

        VehicleAssignmentError.VEHICLE_ARCHIVED -> HttpStatusCode.Conflict

        VehicleAssignmentError.NOT_LINKED -> HttpStatusCode.Conflict

        VehicleAssignmentError.STALE_ASSIGNMENT -> HttpStatusCode.Conflict

        VehicleAssignmentError.SHIFT_OWNED_BY_ANOTHER_SESSION -> HttpStatusCode.Conflict

        VehicleAssignmentError.NOT_ADMIN -> HttpStatusCode.Forbidden

        VehicleAssignmentError.NO_ACTIVE_ASSIGNMENT -> HttpStatusCode.Conflict

        VehicleAssignmentError.TRACKING_NOTICE_REQUIRED -> HttpStatusCode.PreconditionRequired

        VehicleAssignmentError.ALREADY_PAUSED -> HttpStatusCode.Conflict

        VehicleAssignmentError.NOT_PAUSED -> HttpStatusCode.Conflict

        VehicleAssignmentError.LEGAL_HOLD_ACTIVE -> HttpStatusCode.Conflict
    }
