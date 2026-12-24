/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.routing

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.limitedDelete
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.requirePositiveLongParam
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationError
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.deviceInstallation.routing.dto.request.RegisterDeviceInstallationRequestDto
import com.mozgobolt.feature.deviceInstallation.routing.dto.request.UnregisterDeviceInstallationRequestDto
import com.mozgobolt.feature.deviceInstallation.routing.dto.response.toResponseDto
import com.mozgobolt.feature.user.routing.anyAuthenticatedRole
import com.mozgobolt.feature.user.routing.requireVerifiedEmail
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route

private const val INVALID_DEVICE_INSTALLATION_ID = "INVALID_DEVICE_INSTALLATION_ID"

/**
 * No role restriction beyond authentication — both buyers and vendors receive push
 * notifications (vendor pings and buyer proximity alerts), so any authenticated user may
 * register/unregister a device installation.
 */
fun Route.deviceInstallationRoutes(
    deviceInstallationService: DeviceInstallationService,
    isUserEmailVerified: suspend (Long) -> Boolean,
) {
    protectedApi {
        anyAuthenticatedRole {
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before managing device installations",
            ) {
                registerInstallRoute(deviceInstallationService)
                registerUninstallRoutes(deviceInstallationService)
            }
        }
    }
}

private fun Route.registerInstallRoute(deviceInstallationService: DeviceInstallationService) {
    validatedPost<RegisterDeviceInstallationRequestDto>(
        "/device-installations",
        BodyLimit.SMALL,
        RequestTimeout.FAST,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()

        val registerResult =
            deviceInstallationService.registerInstallation(
                userId = userId,
                installationId = request.installationId,
                platform = DevicePlatform.valueOf(request.platform),
            )
        registerResult.fold(
            onSuccess = { deviceInstallation ->
                call.respond(HttpStatusCode.OK, deviceInstallation.toResponseDto())
            },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerUninstallRoutes(deviceInstallationService: DeviceInstallationService) {
    validatedPost<UnregisterDeviceInstallationRequestDto>(
        "/device-installations/unregister",
        BodyLimit.SMALL,
        RequestTimeout.FAST,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()

        respondUnregisterResult(
            call,
            deviceInstallationService.unregisterInstallation(userId, request.installationId),
        )
    }

    limitedDelete(
        "/device-installations/{id}",
        limit = BodyLimit.TINY,
        timeout = RequestTimeout.FAST,
    ) {
        val userId = call.currentUserIdOrNull() ?: return@limitedDelete call.respondUnauthorized()
        val id = call.requirePositiveLongParam("id", INVALID_DEVICE_INSTALLATION_ID) ?: return@limitedDelete

        respondUnregisterResult(call, deviceInstallationService.unregisterInstallationById(userId, id))
    }
}

private suspend fun respondUnregisterResult(
    call: ApplicationCall,
    result: AppResult<Unit, DeviceInstallationError>,
) {
    result.fold(
        onSuccess = { call.respond(HttpStatusCode.NoContent) },
        onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
    )
}

private fun DeviceInstallationError.toHttpStatusCode() =
    when (this) {
        DeviceInstallationError.NOT_FOUND -> HttpStatusCode.NotFound
        DeviceInstallationError.INSTALLATION_OWNED_BY_ANOTHER_USER -> HttpStatusCode.Conflict
    }
