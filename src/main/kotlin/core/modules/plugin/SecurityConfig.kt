/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.auth0.jwt.JWTVerifier
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.domain.security.AuthConstants.CLAIM_TOKEN_FAMILY_ID
import com.mozgobolt.core.domain.security.AuthConstants.CLAIM_TOKEN_TYPE
import com.mozgobolt.core.domain.security.AuthConstants.CLAIM_USER_ID
import com.mozgobolt.core.domain.security.AuthConstants.PROTECT_ENDPOINT_JWT
import com.mozgobolt.core.domain.security.AuthConstants.TOKEN_TYPE_ACCESS
import com.mozgobolt.core.routing.dto.response.respondProblem
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.plugins.di.dependencies

fun Application.configureSecurity() {
    val jwtRealm = "MozgoBolt"
    val accessTokenVerifier: JWTVerifier by dependencies
    val accessTokenSessionValidator: AccessTokenSessionValidator by dependencies

    install(Authentication) {
        jwt(PROTECT_ENDPOINT_JWT) {
            realm = jwtRealm

            verifier(accessTokenVerifier)

            validate { credential ->
                val userId = credential.payload.getClaim(CLAIM_USER_ID).asLong()
                val tokenType = credential.payload.getClaim(CLAIM_TOKEN_TYPE).asString()
                val familyId = credential.payload.getClaim(CLAIM_TOKEN_FAMILY_ID).asString()
                val tokenFamilyId = familyId?.takeIf { it.isNotBlank() }
                val tokenExpiresAt = credential.payload.expiresAt?.toInstant()

                when {
                    userId == null -> {
                        null
                    }

                    tokenType != TOKEN_TYPE_ACCESS -> {
                        null
                    }

                    tokenFamilyId == null -> {
                        null
                    }

                    tokenExpiresAt == null -> {
                        null
                    }

                    else -> {
                        if (
                            accessTokenSessionValidator.isActive(
                                userId = userId,
                                familyId = tokenFamilyId,
                                expiresAt = tokenExpiresAt,
                            )
                        ) {
                            JWTPrincipal(credential.payload)
                        } else {
                            null
                        }
                    }
                }
            }

            challenge { _, _ ->
                val errorDescription = "Token is not valid or has expired"
                val challengeHeader =
                    """Bearer realm="$jwtRealm", error="invalid_token", """ +
                        """error_description="$errorDescription""""
                call.response.headers.append(HttpHeaders.WWWAuthenticate, challengeHeader)
                call.respondProblem(
                    status = HttpStatusCode.Unauthorized,
                    code = "UNAUTHORIZED",
                    detail = errorDescription,
                )
            }
        }
    }
}
