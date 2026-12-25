/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.idempotency.IdempotentResult
import com.mozgobolt.core.data.idempotency.idempotent
import com.mozgobolt.core.data.idempotency.idempotentPrepared
import com.mozgobolt.core.data.idempotency.idempotentResult
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.modules.plugin.AUTH_LIMIT
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.limitedPost
import com.mozgobolt.core.modules.plugin.validatedPatch
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.routing.dto.response.idempotentProblem
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.routing.matchesIfNoneMatch
import com.mozgobolt.core.routing.requireIfMatchVersionOrRespond
import com.mozgobolt.core.routing.respondNotModifiedWithEtag
import com.mozgobolt.core.routing.setVersionEtag
import com.mozgobolt.core.utility.functions.currentTokenFamilyIdOrNull
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.publicRateLimitedApi
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.user.domain.PreparedAccountOperations
import com.mozgobolt.feature.user.domain.UserService
import com.mozgobolt.feature.user.domain.UserSessionService
import com.mozgobolt.feature.user.domain.model.AccountDeletionError
import com.mozgobolt.feature.user.domain.model.ContactInfoError
import com.mozgobolt.feature.user.domain.model.LoginError
import com.mozgobolt.feature.user.domain.model.PasswordResetError
import com.mozgobolt.feature.user.domain.model.PreparedRegistrationContactInfo
import com.mozgobolt.feature.user.domain.model.RefreshError
import com.mozgobolt.feature.user.domain.model.RegisterError
import com.mozgobolt.feature.user.domain.model.UserRegistrationInput
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.domain.model.VerifyEmailError
import com.mozgobolt.feature.user.routing.dto.request.DeleteAccountRequestDto
import com.mozgobolt.feature.user.routing.dto.request.LoginRequestDto
import com.mozgobolt.feature.user.routing.dto.request.PasswordResetConfirmRequestDto
import com.mozgobolt.feature.user.routing.dto.request.PasswordResetRequestDto
import com.mozgobolt.feature.user.routing.dto.request.PasswordResetValidateRequestDto
import com.mozgobolt.feature.user.routing.dto.request.RefreshRequestDto
import com.mozgobolt.feature.user.routing.dto.request.UpdateContactInfoRequestDto
import com.mozgobolt.feature.user.routing.dto.request.UserCreationRequestDto
import com.mozgobolt.feature.user.routing.dto.request.VerifyEmailRequestDto
import com.mozgobolt.feature.user.routing.dto.request.toDomainPatch
import com.mozgobolt.feature.user.routing.dto.response.MessageResponseDto
import com.mozgobolt.feature.user.routing.dto.response.PasswordResetValidateResponseDto
import com.mozgobolt.feature.user.routing.dto.response.SignInResponseDto
import com.mozgobolt.feature.user.routing.dto.response.toCurrentUserResponseDto
import com.mozgobolt.feature.user.routing.dto.response.toResponseDto
import com.mozgobolt.feature.user.service.VERIFICATION_RESEND_COOLDOWN_SECONDS
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlinx.serialization.json.Json

private const val ACCOUNT_ROUTE_PREFIX = "/auth"

fun Route.authRoutes(
    userService: UserService,
    userSessionService: UserSessionService,
    idempotencyStore: IdempotencyStore,
    preparedAccountOperations: PreparedAccountOperations,
    isUserEmailVerified: suspend (Long) -> Boolean = { true },
    allowedOriginHosts: Set<String>? = null,
    refreshTokenMaxAgeSeconds: Long? = null,
) {
    authPublicRoutes(
        userService = userService,
        idempotencyStore = idempotencyStore,
        preparedAccountOperations = preparedAccountOperations,
        allowedOriginHosts = allowedOriginHosts,
        refreshTokenMaxAgeSeconds = refreshTokenMaxAgeSeconds,
    )
    authProtectedRoutes(userService, userSessionService, idempotencyStore, isUserEmailVerified)
}

@Suppress("LongMethod", "CyclomaticComplexMethod", "CognitiveComplexMethod")
private fun Route.authPublicRoutes(
    userService: UserService,
    idempotencyStore: IdempotencyStore,
    preparedAccountOperations: PreparedAccountOperations,
    allowedOriginHosts: Set<String>?,
    refreshTokenMaxAgeSeconds: Long?,
) {
    publicRateLimitedApi(limitName = AUTH_LIMIT) {
        route(ACCOUNT_ROUTE_PREFIX) {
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
                    val registrationResult =
                        preparedRegistration.foldSuspend(
                            onSuccess = preparedAccountOperations::completeUserRegistration,
                            onError = { AppResult.Error(it) },
                        )
                    registrationResult.fold(
                        onError = { registerError ->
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
                        },
                        onSuccess = {
                            IdempotentResult(statusCode = HttpStatusCode.Accepted, body = "")
                        },
                    )
                }
            }

            validatedPost<LoginRequestDto>("/login", BodyLimit.TINY, RequestTimeout.FAST) { request ->
                val signInResult =
                    userService.signInUser(
                        password = request.password,
                        email = request.email,
                    )
                val isCookieTransport = call.isCookieTransportRequested()
                val maxAgeSeconds =
                    refreshTokenMaxAgeSeconds ?: call.application.configuredRefreshTokenMaxAgeSeconds()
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
                        when (error) {
                            LoginError.ACCOUNT_LOCKED,
                            LoginError.INVALID_CREDENTIALS,
                            -> {
                                call.respondProblem(
                                    status = HttpStatusCode.Unauthorized,
                                    code = LoginError.INVALID_CREDENTIALS.name,
                                )
                            }
                        }
                    },
                )
            }

            // Supports empty-body cookie refresh and JSON refresh; JSON mode runs call.receive<RefreshRequestDto>()
            // so global RequestValidation still validates RefreshRequestDto.
            limitedPost("/refresh", BodyLimit.SMALL, RequestTimeout.FAST) {
                handleRefreshRequest(
                    userService = userService,
                    allowedOriginHosts = allowedOriginHosts ?: call.application.configuredAllowedOriginHosts(),
                    refreshTokenMaxAgeSeconds =
                        refreshTokenMaxAgeSeconds ?: call.application.configuredRefreshTokenMaxAgeSeconds(),
                )
            }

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
                    val resetResult =
                        preparedReset.foldSuspend(
                            onSuccess = preparedAccountOperations::completePasswordReset,
                            onError = { AppResult.Error(it) },
                        )
                    resetResult.fold(
                        onSuccess = {
                            idempotentResult(
                                HttpStatusCode.OK,
                                MessageResponseDto("Password reset successfully. You can now log in."),
                            )
                        },
                        onError = { error ->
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
                            idempotentProblem(
                                statusCode = status,
                                code = error.name,
                                shouldCacheResponse = error != PasswordResetError.PASSWORD_CHECK_UNAVAILABLE,
                                responseHeaders = responseHeaders,
                            )
                        },
                    )
                }
            }
        }
    }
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
        if (call.isCookieTransportRequested() || call.refreshTokenCookieOrNull() != null) {
            call.clearRefreshTokenCookie()
        }
        call.respond(HttpStatusCode.NoContent)
    }

    limitedPost("/logout-all", limit = BodyLimit.TINY, timeout = RequestTimeout.FAST) {
        val userId =
            call.currentUserIdOrNull()
                ?: return@limitedPost call.respondUnauthorized()

        userSessionService.logoutAllSessions(userId)
        if (call.isCookieTransportRequested() || call.refreshTokenCookieOrNull() != null) {
            call.clearRefreshTokenCookie()
        }
        call.respond(HttpStatusCode.NoContent)
    }
}

private suspend fun RoutingContext.handleRefreshRequest(
    userService: UserService,
    allowedOriginHosts: Set<String>,
    refreshTokenMaxAgeSeconds: Long,
) {
    if (call.refreshTokenCookieOrNull() != null || call.isCookieTransportRequested()) {
        handleCookieRefresh(userService, allowedOriginHosts, refreshTokenMaxAgeSeconds)
        return
    }
    val request = call.receive<RefreshRequestDto>()
    userService.refreshToken(oldRefreshToken = request.refreshToken).fold(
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

private suspend fun RoutingContext.handleCookieRefresh(
    userService: UserService,
    allowedOriginHosts: Set<String>,
    refreshTokenMaxAgeSeconds: Long,
) {
    if (!call.isValidSameOriginForCookieAuth(allowedOriginHosts)) {
        call.respondProblem(
            status = HttpStatusCode.Forbidden,
            code = CSRF_REJECTED_CODE,
            detail = "Cross-site cookie refresh rejected",
        )
        return
    }
    val cookieToken =
        call.refreshTokenCookieOrNull()
            ?: return call.respondProblem(
                status = HttpStatusCode.Unauthorized,
                code = RefreshError.INVALID_CREDENTIALS.name,
            )
    userService.refreshToken(oldRefreshToken = cookieToken).fold(
        onSuccess = { authResponse ->
            call.setRefreshTokenCookie(authResponse.refreshToken, refreshTokenMaxAgeSeconds)
            call.respond(
                HttpStatusCode.OK,
                SignInResponseDto(accessToken = authResponse.accessToken, refreshToken = null),
            )
        },
        onError = { error ->
            call.clearRefreshTokenCookie()
            respondRefreshError(error)
        },
    )
}

private suspend fun RoutingContext.respondRefreshError(error: RefreshError) {
    val code =
        when (error) {
            RefreshError.TOKEN_REUSE_DETECTED -> "TOKEN_REUSE_DETECTED"
            RefreshError.INVALID_CREDENTIALS -> error.name
        }
    call.respondProblem(status = HttpStatusCode.Unauthorized, code = code)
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

        userSessionService.deleteAccount(userId, request.currentPassword).fold(
            onSuccess = { call.respond(HttpStatusCode.NoContent) },
            onError = { error ->
                val status =
                    when (error) {
                        AccountDeletionError.USER_NOT_FOUND -> HttpStatusCode.NotFound
                        AccountDeletionError.INVALID_CREDENTIALS -> HttpStatusCode.Unauthorized
                        AccountDeletionError.LAST_COMPANY_ADMIN -> HttpStatusCode.Conflict
                    }
                call.respondProblem(status = status, code = error.name)
            },
        )
    }
}
