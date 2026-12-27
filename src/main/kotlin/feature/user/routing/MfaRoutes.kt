/*
 * SPDX-License-Identifier: Apache-2.0
 */

// Detekt 1.23.8 (K1) misses reified io.ktor.server.response.respond inside validatedPost<T> lambdas.
@file:Suppress("UnusedImports")

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.modules.plugin.AUTH_LIMIT
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.user.domain.TotpMfaService
import com.mozgobolt.feature.user.domain.model.MfaError
import com.mozgobolt.feature.user.routing.dto.request.MfaConfirmRequestDto
import com.mozgobolt.feature.user.routing.dto.request.MfaDisableRequestDto
import com.mozgobolt.feature.user.routing.dto.request.MfaSetupRequestDto
import com.mozgobolt.feature.user.routing.dto.response.toResponseDto
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.route

private const val MFA_TOTP_ROUTE_PREFIX = "/auth/mfa/totp"

fun Route.mfaRoutes(totpMfaService: TotpMfaService) {
    protectedApi(limitName = AUTH_LIMIT) {
        anyAuthenticatedRole {
            route(MFA_TOTP_ROUTE_PREFIX) {
                registerTotpSetupRoute(totpMfaService)
                registerTotpConfirmRoute(totpMfaService)
                registerTotpDisableRoute(totpMfaService)
            }
        }
    }
}

private fun Route.registerTotpSetupRoute(totpMfaService: TotpMfaService) {
    validatedPost<MfaSetupRequestDto>(
        path = "/setup",
        limit = BodyLimit.SMALL,
        timeout = RequestTimeout.FAST,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()
        when (val result = totpMfaService.setupTotp(userId = userId, currentPassword = request.currentPassword)) {
            is AppResult.Success -> call.respond(HttpStatusCode.OK, result.data.toResponseDto())
            is AppResult.Error -> call.respondMfaError(result.errorType)
        }
    }
}

private fun Route.registerTotpConfirmRoute(totpMfaService: TotpMfaService) {
    validatedPost<MfaConfirmRequestDto>(
        path = "/confirm",
        limit = BodyLimit.SMALL,
        timeout = RequestTimeout.FAST,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()
        when (val result = totpMfaService.confirmTotp(userId = userId, totpCode = request.totpCode)) {
            is AppResult.Success -> call.respond(HttpStatusCode.OK, result.data.toResponseDto())
            is AppResult.Error -> call.respondMfaError(result.errorType)
        }
    }
}

private fun Route.registerTotpDisableRoute(totpMfaService: TotpMfaService) {
    validatedPost<MfaDisableRequestDto>(
        path = "/disable",
        limit = BodyLimit.SMALL,
        timeout = RequestTimeout.FAST,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()
        val result =
            totpMfaService.disableTotp(
                userId = userId,
                currentPassword = request.currentPassword,
                totpCode = request.totpCode,
                recoveryCode = request.recoveryCode,
            )
        when (result) {
            is AppResult.Success -> call.respond(HttpStatusCode.NoContent)
            is AppResult.Error -> call.respondMfaError(result.errorType)
        }
    }
}

@Suppress("SuspendFunWithCoroutineScopeReceiver")
private suspend fun ApplicationCall.respondMfaError(error: MfaError) {
    respondProblem(status = error.toHttpStatusCode(), code = error.name)
}

private fun MfaError.toHttpStatusCode(): HttpStatusCode =
    when (this) {
        MfaError.INVALID_CREDENTIALS,
        MfaError.INVALID_MFA_CODE,
        -> HttpStatusCode.Unauthorized

        MfaError.ACCOUNT_LOCKED -> HttpStatusCode.TooManyRequests

        MfaError.MFA_ALREADY_ENABLED,
        MfaError.MFA_NOT_ENABLED,
        MfaError.MFA_SETUP_NOT_STARTED,
        -> HttpStatusCode.Conflict
    }
