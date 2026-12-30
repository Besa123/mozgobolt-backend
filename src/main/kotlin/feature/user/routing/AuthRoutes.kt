/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.idempotency.IdempotentResult
import com.mozgobolt.core.data.idempotency.idempotent
import com.mozgobolt.core.domain.security.DpopVerifier
import com.mozgobolt.core.modules.plugin.AUTH_LIMIT
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.OptionalDpopProofResult
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.limitedPost
import com.mozgobolt.core.modules.plugin.respondDpopReplayStoreUnavailable
import com.mozgobolt.core.modules.plugin.respondInvalidDpopProof
import com.mozgobolt.core.modules.plugin.validatedPatch
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.modules.plugin.verifyOptionalDpopProof
import com.mozgobolt.core.routing.dto.response.idempotentProblem
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.routing.matchesIfNoneMatch
import com.mozgobolt.core.routing.requireIfMatchVersionOrRespond
import com.mozgobolt.core.routing.respondNotModifiedWithEtag
import com.mozgobolt.core.routing.setVersionEtag
import com.mozgobolt.core.utility.functions.currentTokenFamilyIdOrNull
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.user.domain.PreparedAccountOperations
import com.mozgobolt.feature.user.domain.UserService
import com.mozgobolt.feature.user.domain.UserSessionService
import com.mozgobolt.feature.user.domain.model.AccountDeletionError
import com.mozgobolt.feature.user.domain.model.ContactInfoError
import com.mozgobolt.feature.user.domain.model.RefreshError
import com.mozgobolt.feature.user.domain.model.VerifyEmailError
import com.mozgobolt.feature.user.routing.dto.request.DeleteAccountRequestDto
import com.mozgobolt.feature.user.routing.dto.request.RefreshRequestDto
import com.mozgobolt.feature.user.routing.dto.request.UpdateContactInfoRequestDto
import com.mozgobolt.feature.user.routing.dto.request.toDomainPatch
import com.mozgobolt.feature.user.routing.dto.response.SignInResponseDto
import com.mozgobolt.feature.user.routing.dto.response.toCurrentUserResponseDto
import com.mozgobolt.feature.user.routing.dto.response.toResponseDto
import com.mozgobolt.feature.user.service.VERIFICATION_RESEND_COOLDOWN_SECONDS
import com.mozgobolt.feature.user.service.parseUserAgentSummary
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.application
import io.ktor.server.routing.get
import io.ktor.server.routing.route

internal const val ACCOUNT_ROUTE_PREFIX = "/auth"

@Suppress("LongParameterList")
fun Route.authRoutes(
    userService: UserService,
    userSessionService: UserSessionService,
    idempotencyStore: IdempotencyStore,
    preparedAccountOperations: PreparedAccountOperations,
    dpopVerifier: DpopVerifier,
    isUserEmailVerified: suspend (Long) -> Boolean = { true },
    allowedOriginHosts: Set<String> = application.configuredAllowedOriginHosts(),
    refreshTokenMaxAgeSeconds: Long = application.configuredRefreshTokenMaxAgeSeconds(),
    isDpopRequired: Boolean = false,
) {
    authPublicRoutes(
        userService = userService,
        idempotencyStore = idempotencyStore,
        preparedAccountOperations = preparedAccountOperations,
        allowedOriginHosts = allowedOriginHosts,
        refreshTokenMaxAgeSeconds = refreshTokenMaxAgeSeconds,
        dpopVerifier = dpopVerifier,
        isDpopRequired = isDpopRequired,
    )
    authProtectedRoutes(userService, userSessionService, idempotencyStore, isUserEmailVerified)
    activeSessionRoutes(userSessionService)
}

private fun Route.authProtectedRoutes(
    userService: UserService,
    userSessionService: UserSessionService,
    idempotencyStore: IdempotencyStore,
    isUserEmailVerified: suspend (Long) -> Boolean,
) {
    protectedApi {
        anyAuthenticatedRole {
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before updating contact info",
            ) {
                registerUpdateContactInfoRoute(userService)
            }
            route(ACCOUNT_ROUTE_PREFIX) {
                registerCurrentUserRoute(userService)
                registerLogoutRoutes(userSessionService)
            }
        }
    }

    protectedApi(limitName = AUTH_LIMIT) {
        anyAuthenticatedRole {
            route(ACCOUNT_ROUTE_PREFIX) {
                registerAccountDeletionRoute(userSessionService)
                registerResendVerificationRoute(userService, idempotencyStore)
            }
        }
    }
}

private fun Route.registerCurrentUserRoute(userService: UserService) {
    get("/me") {
        val userId =
            call.currentUserIdOrNull()
                ?: return@get call.respondUnauthorized()
        val currentUser =
            userService.findCurrentUser(userId)
                ?: return@get call.respondProblem(
                    status = HttpStatusCode.NotFound,
                    code = "USER_NOT_FOUND",
                )

        if (call.matchesIfNoneMatch(currentUser.version)) {
            call.respondNotModifiedWithEtag(currentUser.version)
        } else {
            call.setVersionEtag(currentUser.version)
            call.respond(HttpStatusCode.OK, currentUser.toCurrentUserResponseDto())
        }
    }
}

private fun Route.registerLogoutRoutes(userSessionService: UserSessionService) {
    limitedPost("/logout", limit = BodyLimit.TINY, timeout = RequestTimeout.FAST) {
        val userId =
            call.currentUserIdOrNull()
                ?: return@limitedPost call.respondUnauthorized()
        val familyId =
            call.currentTokenFamilyIdOrNull()
                ?: return@limitedPost call.respondUnauthorized()

        userSessionService.logoutUser(userId = userId, familyId = familyId)
        if (shouldClearRefreshCookie(call, userSessionService, userId, expectedFamilyId = familyId)) {
            call.clearRefreshTokenCookie()
        }
        call.respond(HttpStatusCode.NoContent)
    }

    limitedPost("/logout-all", limit = BodyLimit.TINY, timeout = RequestTimeout.FAST) {
        val userId =
            call.currentUserIdOrNull()
                ?: return@limitedPost call.respondUnauthorized()

        userSessionService.logoutAllSessions(userId)
        if (shouldClearRefreshCookie(call, userSessionService, userId)) {
            call.clearRefreshTokenCookie()
        }
        call.respond(HttpStatusCode.NoContent)
    }
}

internal suspend fun RoutingContext.handleRefreshRequest(
    userService: UserService,
    allowedOriginHosts: Set<String>,
    refreshTokenMaxAgeSeconds: Long,
    dpopVerifier: DpopVerifier,
    isDpopRequired: Boolean = false,
) {
    val isCookieMode = call.refreshTokenCookieOrNull() != null || call.isCookieTransportRequested()
    // Enforce CSRF origin validation before DPoP crypto/Valkey replay work on cookie refreshes.
    if (isCookieMode && !call.isValidSameOriginForCookieAuth(allowedOriginHosts)) {
        call.respondProblem(
            status = HttpStatusCode.Forbidden,
            code = CSRF_REJECTED_CODE,
            detail = "Cross-site cookie refresh rejected",
        )
        return
    }
    val dpopJkt =
        when (val dpopResult = call.verifyOptionalDpopProof(dpopVerifier, isDpopRequired)) {
            OptionalDpopProofResult.Unbound -> {
                null
            }

            is OptionalDpopProofResult.Bound -> {
                dpopResult.jkt
            }

            OptionalDpopProofResult.InvalidProof -> {
                call.respondInvalidDpopProof()
                return
            }

            OptionalDpopProofResult.ReplayStoreUnavailable -> {
                call.respondDpopReplayStoreUnavailable()
                return
            }
        }
    val userAgentSummary = parseUserAgentSummary(call.request.header(HttpHeaders.UserAgent))
    if (isCookieMode) {
        handleCookieRefresh(
            userService = userService,
            refreshTokenMaxAgeSeconds = refreshTokenMaxAgeSeconds,
            dpopJkt = dpopJkt,
            userAgentSummary = userAgentSummary,
        )
    } else {
        val request = call.receive<RefreshRequestDto>()
        val refreshResult =
            userService.refreshToken(
                oldRefreshToken = request.refreshToken,
                dpopJkt = dpopJkt,
                userAgentSummary = userAgentSummary,
            )
        refreshResult.fold(
            onSuccess = { authResponse ->
                call.respond(
                    HttpStatusCode.OK,
                    SignInResponseDto(
                        accessToken = authResponse.accessToken,
                        refreshToken = authResponse.refreshToken,
                    ),
                )
            },
            onError = { error -> respondRefreshError(error) },
        )
    }
}

private suspend fun RoutingContext.handleCookieRefresh(
    userService: UserService,
    refreshTokenMaxAgeSeconds: Long,
    dpopJkt: String?,
    userAgentSummary: String?,
) {
    val cookieToken =
        call.refreshTokenCookieOrNull()
            ?: return call.respondProblem(
                status = HttpStatusCode.Unauthorized,
                code = RefreshError.INVALID_CREDENTIALS.name,
            )
    val refreshResult =
        userService.refreshToken(
            oldRefreshToken = cookieToken,
            dpopJkt = dpopJkt,
            userAgentSummary = userAgentSummary,
        )
    refreshResult.fold(
        onSuccess = { authResponse ->
            call.setRefreshTokenCookie(authResponse.refreshToken, refreshTokenMaxAgeSeconds)
            call.respond(
                HttpStatusCode.OK,
                SignInResponseDto(accessToken = authResponse.accessToken, refreshToken = null),
            )
        },
        onError = { error ->
            val shouldKeepCookie =
                error == RefreshError.REFRESH_ALREADY_ROTATED || error == RefreshError.INVALID_DPOP_PROOF
            if (!shouldKeepCookie) {
                call.clearRefreshTokenCookie()
            }
            respondRefreshError(error)
        },
    )
}

private suspend fun RoutingContext.respondRefreshError(error: RefreshError) {
    when (error) {
        RefreshError.TOKEN_REUSE_DETECTED -> {
            call.respondProblem(status = HttpStatusCode.Unauthorized, code = "TOKEN_REUSE_DETECTED")
        }

        RefreshError.INVALID_CREDENTIALS -> {
            call.respondProblem(status = HttpStatusCode.Unauthorized, code = error.name)
        }

        RefreshError.INVALID_DPOP_PROOF -> {
            call.respondInvalidDpopProof()
        }

        RefreshError.REFRESH_ALREADY_ROTATED -> {
            call.response.header(HttpHeaders.RetryAfter, "1")
            call.respondProblem(
                status = HttpStatusCode.Conflict,
                code = "REFRESH_ALREADY_ROTATED",
                detail = "Refresh token was already rotated concurrently; retry with the replacement token",
            )
        }
    }
}

private fun Route.registerResendVerificationRoute(
    userService: UserService,
    idempotencyStore: IdempotencyStore,
) {
    limitedPost("/resend-verification", limit = BodyLimit.TINY, timeout = RequestTimeout.FAST) {
        val userId =
            call.currentUserIdOrNull()
                ?: return@limitedPost call.respondUnauthorized()

        idempotent(idempotencyStore, requestFingerprint = "resend-verification:$userId") {
            userService.resendVerificationEmail(userId).fold(
                onSuccess = { IdempotentResult(HttpStatusCode.NoContent, "") },
                onError = { error ->
                    val status =
                        when (error) {
                            VerifyEmailError.ALREADY_VERIFIED -> HttpStatusCode.Conflict
                            VerifyEmailError.INVALID_TOKEN -> HttpStatusCode.Unauthorized
                            VerifyEmailError.EXPIRED_TOKEN -> HttpStatusCode.Gone
                            VerifyEmailError.COOLDOWN_ACTIVE -> HttpStatusCode.TooManyRequests
                        }
                    val responseHeaders =
                        if (error == VerifyEmailError.COOLDOWN_ACTIVE) {
                            mapOf(HttpHeaders.RetryAfter to VERIFICATION_RESEND_COOLDOWN_SECONDS.toString())
                        } else {
                            emptyMap()
                        }
                    idempotentProblem(
                        statusCode = status,
                        code = error.name,
                        shouldCacheResponse = error != VerifyEmailError.COOLDOWN_ACTIVE,
                        responseHeaders = responseHeaders,
                    )
                },
            )
        }
    }
}

private fun Route.registerUpdateContactInfoRoute(userService: UserService) {
    validatedPatch<UpdateContactInfoRequestDto>(
        "/users/me/contact-info",
        BodyLimit.TINY,
        RequestTimeout.FAST,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPatch call.respondUnauthorized()
        val expectedVersion = call.requireIfMatchVersionOrRespond() ?: return@validatedPatch

        userService
            .updateContactInfo(
                userId = userId,
                patch = request.toDomainPatch(),
                expectedVersion = expectedVersion,
            )
            .fold(
                onSuccess = { updated ->
                    call.setVersionEtag(updated.version)
                    call.respond(HttpStatusCode.OK, updated.toResponseDto())
                },
                onError = { error ->
                    val status =
                        when (error) {
                            ContactInfoError.USER_NOT_FOUND -> HttpStatusCode.NotFound

                            ContactInfoError.PRECONDITION_FAILED -> HttpStatusCode.PreconditionFailed

                            ContactInfoError.INVALID_CONTACT_INFO,
                            ContactInfoError.INVALID_PHONE_NUMBER,
                            ContactInfoError.INVALID_WHATSAPP_NUMBER,
                            ContactInfoError.INVALID_VIBER_NUMBER,
                            ContactInfoError.INVALID_MESSENGER_USERNAME,
                            -> HttpStatusCode.BadRequest
                        }
                    call.respondProblem(status = status, code = error.name)
                },
            )
    }
}

private fun Route.registerAccountDeletionRoute(userSessionService: UserSessionService) {
    validatedPost<DeleteAccountRequestDto>(
        "/delete-account",
        BodyLimit.TINY,
        RequestTimeout.FAST,
    ) { request ->
        val userId =
            call.currentUserIdOrNull()
                ?: return@validatedPost call.respondUnauthorized()

        val shouldClearCookie = shouldClearRefreshCookie(call, userSessionService, userId)
        userSessionService.deleteAccount(userId, request.currentPassword).fold(
            onSuccess = {
                if (shouldClearCookie) {
                    call.clearRefreshTokenCookie()
                }
                call.respond(HttpStatusCode.NoContent)
            },
            onError = { error ->
                val status =
                    when (error) {
                        AccountDeletionError.USER_NOT_FOUND -> HttpStatusCode.NotFound

                        AccountDeletionError.INVALID_CREDENTIALS -> HttpStatusCode.Unauthorized

                        AccountDeletionError.LAST_COMPANY_ADMIN,
                        AccountDeletionError.LEGAL_HOLD_ACTIVE,
                        -> HttpStatusCode.Conflict
                    }
                call.respondProblem(status = status, code = error.name)
            },
        )
    }
}
