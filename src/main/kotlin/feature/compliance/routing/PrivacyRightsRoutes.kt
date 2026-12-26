/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.idempotency.idempotent
import com.mozgobolt.core.data.idempotency.idempotentResult
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.limitedDelete
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.routing.dto.response.idempotentProblem
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.compliance.domain.PrivacyRightsService
import com.mozgobolt.feature.compliance.domain.model.PrivacyExportScope
import com.mozgobolt.feature.compliance.domain.model.PrivacyRightsError
import com.mozgobolt.feature.compliance.routing.dto.request.RequestRestrictionRequestDto
import com.mozgobolt.feature.compliance.routing.dto.response.toResponseDto
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import com.mozgobolt.feature.user.routing.anyAuthenticatedRole
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.json.Json
import java.util.Locale

private const val PRIVACY_EXPORT_PATH = "/privacy/export"
private const val PRIVACY_RESTRICTION_PATH = "/privacy/restriction"
private const val QUERY_PARAM_SCOPE = "scope"

fun Route.privacyRightsRoutes(
    privacyRightsService: PrivacyRightsService,
    idempotencyStore: IdempotencyStore,
) {
    // GDPR Arts. 15, 18, and 20 rights remain accessible even when email is unverified or processing is restricted.
    protectedApi {
        anyAuthenticatedRole {
            registerPrivacyExportRoute(privacyRightsService)
            registerRequestRestrictionRoute(privacyRightsService, idempotencyStore)
            registerLiftRestrictionRoute(privacyRightsService)
        }
    }
}

private fun Route.registerPrivacyExportRoute(privacyRightsService: PrivacyRightsService) {
    get(PRIVACY_EXPORT_PATH) {
        val userId = call.currentUserIdOrNull() ?: return@get call.respondUnauthorized()
        val scope = parseExportScopeOrRespond(call) ?: return@get
        privacyRightsService.exportPersonalData(userId = userId, scope = scope).fold(
            onSuccess = { export -> call.respond(HttpStatusCode.OK, export.toResponseDto()) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerRequestRestrictionRoute(
    privacyRightsService: PrivacyRightsService,
    idempotencyStore: IdempotencyStore,
) {
    validatedPost<RequestRestrictionRequestDto>(
        path = PRIVACY_RESTRICTION_PATH,
        limit = BodyLimit.TINY,
        timeout = RequestTimeout.STANDARD,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()
        val state = ProcessingRestrictionState.valueOf(request.state)
        idempotent(
            idempotencyStore,
            requestFingerprint = "$userId:${Json.encodeToString(request)}",
        ) {
            privacyRightsService
                .requestRestriction(
                    userId = userId,
                    state = state,
                    reason = request.reason,
                )
                .fold(
                    onSuccess = { status ->
                        idempotentResult(
                            statusCode = HttpStatusCode.OK,
                            body = status.toResponseDto(),
                        )
                    },
                    onError = { error ->
                        idempotentProblem(
                            statusCode = error.toHttpStatusCode(),
                            code = error.name,
                        )
                    },
                )
        }
    }
}

private fun Route.registerLiftRestrictionRoute(privacyRightsService: PrivacyRightsService) {
    limitedDelete(
        path = PRIVACY_RESTRICTION_PATH,
        limit = BodyLimit.TINY,
        timeout = RequestTimeout.FAST,
    ) {
        val userId = call.currentUserIdOrNull() ?: return@limitedDelete call.respondUnauthorized()
        privacyRightsService.liftRestriction(userId).fold(
            onSuccess = { status -> call.respond(HttpStatusCode.OK, status.toResponseDto()) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private suspend fun parseExportScopeOrRespond(call: ApplicationCall): PrivacyExportScope? {
    val rawValues =
        call.request.queryParameters.getAll(QUERY_PARAM_SCOPE)
            ?: return PrivacyExportScope.ACCESS
    val single =
        rawValues.singleOrNull()?.run {
            trim().uppercase(Locale.ROOT)
        }
    val parsed =
        single?.let { candidate ->
            PrivacyExportScope.entries.firstOrNull { it.name == candidate }
        }
    if (parsed == null) {
        call.respondProblem(
            status = HttpStatusCode.BadRequest,
            code = PrivacyRightsError.INVALID_EXPORT_SCOPE.name,
            detail = "scope must be 'access' or 'portability'",
        )
    }
    return parsed
}

private fun PrivacyRightsError.toHttpStatusCode(): HttpStatusCode =
    when (this) {
        PrivacyRightsError.USER_NOT_FOUND -> HttpStatusCode.NotFound
        PrivacyRightsError.INVALID_RESTRICTION_STATE -> HttpStatusCode.BadRequest
        PrivacyRightsError.INVALID_RESTRICTION_REASON -> HttpStatusCode.BadRequest
        PrivacyRightsError.INVALID_EXPORT_SCOPE -> HttpStatusCode.BadRequest
    }
