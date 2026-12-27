/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.idempotency.IdempotentResult
import com.mozgobolt.core.data.idempotency.idempotent
import com.mozgobolt.core.data.idempotency.idempotentPrepared
import com.mozgobolt.core.data.idempotency.idempotentResult
import com.mozgobolt.core.domain.security.DpopVerifier
import com.mozgobolt.core.modules.plugin.AUTH_LIMIT
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.OptionalDpopProofResult
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.limitedPost
import com.mozgobolt.core.modules.plugin.respondDpopReplayStoreUnavailable
import com.mozgobolt.core.modules.plugin.respondInvalidDpopProof
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.modules.plugin.verifyOptionalDpopProof
import com.mozgobolt.core.routing.dto.response.idempotentProblem
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.publicRateLimitedApi
import com.mozgobolt.feature.user.domain.PreparedAccountOperations
import com.mozgobolt.feature.user.domain.UserService
import com.mozgobolt.feature.user.domain.model.LoginError
import com.mozgobolt.feature.user.domain.model.PasswordResetError
import com.mozgobolt.feature.user.domain.model.PreparedRegistrationContactInfo
import com.mozgobolt.feature.user.domain.model.RegisterError
import com.mozgobolt.feature.user.domain.model.UserRegistrationInput
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.domain.model.VerifyEmailError
import com.mozgobolt.feature.user.routing.dto.request.LoginRequestDto
import com.mozgobolt.feature.user.routing.dto.request.PasswordResetConfirmRequestDto
import com.mozgobolt.feature.user.routing.dto.request.PasswordResetRequestDto
import com.mozgobolt.feature.user.routing.dto.request.PasswordResetValidateRequestDto
import com.mozgobolt.feature.user.routing.dto.request.UserCreationRequestDto
import com.mozgobolt.feature.user.routing.dto.request.VerifyEmailRequestDto
import com.mozgobolt.feature.user.routing.dto.response.MessageResponseDto
import com.mozgobolt.feature.user.routing.dto.response.PasswordResetValidateResponseDto
import com.mozgobolt.feature.user.routing.dto.response.SignInResponseDto
import com.mozgobolt.feature.user.service.parseUserAgentSummary
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.route
import kotlinx.serialization.json.Json

@Suppress("LongParameterList")
internal fun Route.authPublicRoutes(
    userService: UserService,
    idempotencyStore: IdempotencyStore,
    preparedAccountOperations: PreparedAccountOperations,
    allowedOriginHosts: Set<String>?,
    refreshTokenMaxAgeSeconds: Long?,
    dpopVerifier: DpopVerifier? = null,
    isDpopRequired: Boolean = false,
) {
    publicRateLimitedApi(limitName = AUTH_LIMIT) {
        route(ACCOUNT_ROUTE_PREFIX) {
            registerAccountRegistrationRoute(idempotencyStore, preparedAccountOperations)
            registerLoginRoute(
                userService = userService,
                refreshTokenMaxAgeSeconds = refreshTokenMaxAgeSeconds,
                dpopVerifier = dpopVerifier,
                isDpopRequired = isDpopRequired,
            )
            registerRefreshRoute(
                userService = userService,
                allowedOriginHosts = allowedOriginHosts,
                refreshTokenMaxAgeSeconds = refreshTokenMaxAgeSeconds,
                dpopVerifier = dpopVerifier,
                isDpopRequired = isDpopRequired,
            )
            registerVerifyEmailRoute(userService)
            registerPasswordResetRequestRoute(userService, idempotencyStore)
            registerPasswordResetValidateRoute(userService)
            registerPasswordResetConfirmRoute(idempotencyStore, preparedAccountOperations)
        }
    }
}

private fun Route.registerAccountRegistrationRoute(
    idempotencyStore: IdempotencyStore,
    preparedAccountOperations: PreparedAccountOperations,
) {
    validatedPost<UserCreationRequestDto>("/register", BodyLimit.TINY, RequestTimeout.FAST) { request ->
        idempotentPrepared(
            idempotencyStore,
            requestFingerprint = Json.encodeToString(request),
            prepare = {
                preparedAccountOperations.prepareUserRegistration(
                    UserRegistrationInput(
                        password = request.password,
                        email = request.email,
                        name = request.name,
                        role = UserRole.valueOf(request.role),
                        contactInfo =
                            PreparedRegistrationContactInfo(
                                phoneNumber = request.phoneNumber,
                                whatsappNumber = request.whatsappNumber,
                                viberNumber = request.viberNumber,
                                messengerUsername = request.messengerUsername,
                            ),
                    ),
                )
            },
        ) { preparedRegistration ->
            preparedRegistration
                .flatMapSuspend(preparedAccountOperations::completeUserRegistration)
                .fold(
                    onError = { registerError -> mapRegistrationErrorToIdempotentResult(registerError) },
                    onSuccess = { IdempotentResult(statusCode = HttpStatusCode.Accepted, body = "") },
                )
        }
    }
}

private fun RoutingContext.mapRegistrationErrorToIdempotentResult(registerError: RegisterError): IdempotentResult =
    when (registerError) {
        // Indistinguishable from new registration to prevent unauthenticated email enumeration.
        RegisterError.ALREADY_EXISTS -> {
            IdempotentResult(statusCode = HttpStatusCode.Accepted, body = "")
        }

        RegisterError.PASSWORD_CHECK_UNAVAILABLE -> {
            idempotentProblem(
                statusCode = HttpStatusCode.ServiceUnavailable,
                code = registerError.name,
                shouldCacheResponse = false,
            )
        }

        RegisterError.WEAK_PASSWORD,
        RegisterError.INVALID_EMAIL,
        RegisterError.INVALID_NAME,
        RegisterError.INVALID_PHONE_NUMBER,
        RegisterError.INVALID_MESSENGER_USERNAME,
        -> {
            idempotentProblem(
                statusCode = HttpStatusCode.BadRequest,
                code = registerError.name,
                shouldCacheResponse = true,
            )
        }
    }

private fun Route.registerLoginRoute(
    userService: UserService,
    refreshTokenMaxAgeSeconds: Long?,
    dpopVerifier: DpopVerifier?,
    isDpopRequired: Boolean,
) {
    validatedPost<LoginRequestDto>("/login", BodyLimit.TINY, RequestTimeout.FAST) { request ->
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
                    return@validatedPost
                }

                OptionalDpopProofResult.ReplayStoreUnavailable -> {
                    call.respondDpopReplayStoreUnavailable()
                    return@validatedPost
                }
            }
        val signInResult =
            userService.signInUser(
                password = request.password,
                email = request.email,
                totpCode = request.totpCode,
                recoveryCode = request.recoveryCode,
                dpopJkt = dpopJkt,
                userAgentSummary = parseUserAgentSummary(call.request.header(HttpHeaders.UserAgent)),
            )
        val isCookieTransport = call.isCookieTransportRequested()
        val maxAgeSeconds =
            refreshTokenMaxAgeSeconds ?: call.application.configuredRefreshTokenMaxAgeSeconds()
        respondSignInResult(
            signInResult = signInResult,
            isCookieTransport = isCookieTransport,
            maxAgeSeconds = maxAgeSeconds,
        )
    }
}

private suspend fun RoutingContext.respondSignInResult(
    signInResult: com.mozgobolt.core.domain.AppResult<com.mozgobolt.feature.user.domain.model.AuthResponse, LoginError>,
    isCookieTransport: Boolean,
    maxAgeSeconds: Long,
) {
    signInResult.fold(
        onSuccess = { authResponse ->
            if (isCookieTransport) {
                call.setRefreshTokenCookie(authResponse.refreshToken, maxAgeSeconds)
                call.respond(
                    HttpStatusCode.OK,
                    SignInResponseDto(accessToken = authResponse.accessToken, refreshToken = null),
                )
            } else {
                call.respond(
                    HttpStatusCode.OK,
                    SignInResponseDto(
                        accessToken = authResponse.accessToken,
                        refreshToken = authResponse.refreshToken,
                    ),
                )
            }
        },
        onError = { error ->
            val code =
                when (error) {
                    LoginError.ACCOUNT_LOCKED,
                    LoginError.INVALID_CREDENTIALS,
                    -> LoginError.INVALID_CREDENTIALS.name

                    LoginError.MFA_REQUIRED,
                    LoginError.INVALID_MFA_CODE,
                    -> error.name
                }
            call.respondProblem(status = HttpStatusCode.Unauthorized, code = code)
        },
    )
}

private fun Route.registerRefreshRoute(
    userService: UserService,
    allowedOriginHosts: Set<String>?,
    refreshTokenMaxAgeSeconds: Long?,
    dpopVerifier: DpopVerifier?,
    isDpopRequired: Boolean,
) {
    // Supports empty-body cookie refresh and JSON refresh; JSON mode runs call.receive<RefreshRequestDto>()
    // so global RequestValidation still validates RefreshRequestDto.
    limitedPost("/refresh", BodyLimit.SMALL, RequestTimeout.FAST) {
        handleRefreshRequest(
            userService = userService,
            allowedOriginHosts = allowedOriginHosts ?: call.application.configuredAllowedOriginHosts(),
            refreshTokenMaxAgeSeconds =
                refreshTokenMaxAgeSeconds ?: call.application.configuredRefreshTokenMaxAgeSeconds(),
            dpopVerifier = dpopVerifier,
            isDpopRequired = isDpopRequired,
        )
    }
}

private fun Route.registerVerifyEmailRoute(userService: UserService) {
    validatedPost<VerifyEmailRequestDto>(
        "/verify-email",
        BodyLimit.SMALL,
        RequestTimeout.FAST,
    ) { request ->
        userService.verifyEmail(request.token).fold(
            onSuccess = { call.respond(HttpStatusCode.NoContent) },
            onError = { error ->
                val status =
                    when (error) {
                        VerifyEmailError.INVALID_TOKEN -> HttpStatusCode.BadRequest
                        VerifyEmailError.EXPIRED_TOKEN -> HttpStatusCode.Gone
                        VerifyEmailError.ALREADY_VERIFIED -> HttpStatusCode.Conflict
                        VerifyEmailError.COOLDOWN_ACTIVE -> HttpStatusCode.TooManyRequests
                    }
                call.respondProblem(status = status, code = error.name)
            },
        )
    }
}

private fun Route.registerPasswordResetRequestRoute(
    userService: UserService,
    idempotencyStore: IdempotencyStore,
) {
    validatedPost<PasswordResetRequestDto>(
        "/password-reset/request",
        BodyLimit.TINY,
        RequestTimeout.FAST,
    ) { request ->
        idempotent(
            idempotencyStore,
            requestFingerprint = "password-reset-request:${Json.encodeToString(request)}",
        ) {
            userService.requestPasswordReset(request.email)
            idempotentResult(
                HttpStatusCode.OK,
                MessageResponseDto("If an account exists, a password reset link has been sent."),
            )
        }
    }
}

private fun Route.registerPasswordResetValidateRoute(userService: UserService) {
    validatedPost<PasswordResetValidateRequestDto>(
        "/password-reset/validate",
        BodyLimit.SMALL,
        RequestTimeout.FAST,
    ) { request ->
        userService.validatePasswordResetToken(request.token).fold(
            onSuccess = {
                call.respond(
                    HttpStatusCode.OK,
                    PasswordResetValidateResponseDto(valid = true),
                )
            },
            onError = { error ->
                val status =
                    if (error == PasswordResetError.EXPIRED_TOKEN) {
                        HttpStatusCode.Gone
                    } else {
                        HttpStatusCode.BadRequest
                    }
                call.respondProblem(status = status, code = error.name)
            },
        )
    }
}

private fun Route.registerPasswordResetConfirmRoute(
    idempotencyStore: IdempotencyStore,
    preparedAccountOperations: PreparedAccountOperations,
) {
    validatedPost<PasswordResetConfirmRequestDto>(
        "/password-reset/confirm",
        BodyLimit.SMALL,
        RequestTimeout.FAST,
    ) { request ->
        idempotentPrepared(
            idempotencyStore,
            requestFingerprint = "password-reset-confirm:${Json.encodeToString(request)}",
            prepare = { preparedAccountOperations.preparePasswordReset(request.token, request.newPassword) },
        ) { preparedReset ->
            preparedReset
                .flatMapSuspend(preparedAccountOperations::completePasswordReset)
                .fold(
                    onSuccess = {
                        idempotentResult(
                            HttpStatusCode.OK,
                            MessageResponseDto("Password reset successfully. You can now log in."),
                        )
                    },
                    onError = { error -> mapPasswordResetErrorToIdempotentResult(error) },
                )
        }
    }
}

private fun RoutingContext.mapPasswordResetErrorToIdempotentResult(error: PasswordResetError): IdempotentResult {
    val status =
        when (error) {
            PasswordResetError.EXPIRED_TOKEN -> HttpStatusCode.Gone

            PasswordResetError.ACCOUNT_LOCKED -> HttpStatusCode.TooManyRequests

            PasswordResetError.PASSWORD_CHECK_UNAVAILABLE -> HttpStatusCode.ServiceUnavailable

            PasswordResetError.INVALID_TOKEN,
            PasswordResetError.WEAK_PASSWORD,
            PasswordResetError.SAME_AS_OLD,
            PasswordResetError.USER_NOT_FOUND,
            -> HttpStatusCode.BadRequest
        }
    val responseHeaders =
        if (error == PasswordResetError.ACCOUNT_LOCKED) {
            mapOf(HttpHeaders.RetryAfter to "60")
        } else {
            emptyMap()
        }
    return idempotentProblem(
        statusCode = status,
        code = error.name,
        shouldCacheResponse = error != PasswordResetError.PASSWORD_CHECK_UNAVAILABLE,
        responseHeaders = responseHeaders,
    )
}
