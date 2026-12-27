/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.interfaces.Payload
import com.mozgobolt.core.data.security.DpopProofVerifier
import com.mozgobolt.core.data.security.InMemoryDpopReplayCache
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.domain.security.AuthConstants.CLAIM_CNF
import com.mozgobolt.core.domain.security.AuthConstants.CLAIM_JKT
import com.mozgobolt.core.domain.security.AuthConstants.CLAIM_TOKEN_FAMILY_ID
import com.mozgobolt.core.domain.security.AuthConstants.CLAIM_TOKEN_TYPE
import com.mozgobolt.core.domain.security.AuthConstants.CLAIM_USER_ID
import com.mozgobolt.core.domain.security.AuthConstants.PROTECT_ENDPOINT_JWT
import com.mozgobolt.core.domain.security.AuthConstants.SCHEME_BEARER
import com.mozgobolt.core.domain.security.AuthConstants.SCHEME_DPOP
import com.mozgobolt.core.domain.security.AuthConstants.TOKEN_TYPE_ACCESS
import com.mozgobolt.core.domain.security.DpopProofContext
import com.mozgobolt.core.domain.security.DpopValidationResult
import com.mozgobolt.core.domain.security.DpopVerifier
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.appEnvironment
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.ALLOW_ANONYMOUS_JWT_FALLBACK_KEY
import com.mozgobolt.core.utility.functions.runSuspendCatching
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.jwt.JWTCredential
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.resolve
import io.ktor.server.request.httpMethod
import java.time.Instant

private const val DPOP_RETRY_AFTER_SECONDS = "5"
private val EXPECTED_CNF_KEYS = setOf(CLAIM_JKT)

private data class RequiredAccessClaims(
    val userId: Long,
    val familyId: String,
    val expiresAt: Instant,
)

private sealed interface CnfClaimExtraction {
    data object Absent : CnfClaimExtraction

    data class Bound(
        val jkt: String,
    ) : CnfClaimExtraction

    data object Malformed : CnfClaimExtraction
}

private class LazyDpopSecurityPolicy(
    private val app: Application,
    private val isProductionHardened: Boolean,
) {
    @Volatile
    private var cachedVerifier: DpopVerifier? = null

    @Volatile
    private var isDpopRequiredCached: Boolean? = null

    suspend fun verifier(): DpopVerifier {
        cachedVerifier?.let { return it }
        val resolved =
            resolveOptionalSecurityDependency<DpopVerifier>(app, isProductionHardened)
                ?: DpopProofVerifier(InMemoryDpopReplayCache())
        cachedVerifier = resolved
        return resolved
    }

    suspend fun isDpopRequired(): Boolean {
        isDpopRequiredCached?.let { return it }
        val appConfig = resolveOptionalSecurityDependency<AppConfig>(app, isProductionHardened)
        val configFlag =
            app.environment.config
                .propertyOrNull("app.security.isDpopRequired")
                ?.run { getString().toBooleanStrictOrNull() }
        val configuredFlag = appConfig?.run { security.isDpopRequired }
        val isRequired = (configuredFlag ?: configFlag) == true
        isDpopRequiredCached = isRequired
        return isRequired
    }
}

fun Application.configureSecurity() {
    val jwtRealm = "MozgoBolt"
    val accessTokenVerifier: JWTVerifier by dependencies
    val accessTokenSessionValidator: AccessTokenSessionValidator by dependencies
    val dpopPolicy = LazyDpopSecurityPolicy(app = this, isProductionHardened = appEnvironment().isProductionHardened)

    install(Authentication) {
        jwt(PROTECT_ENDPOINT_JWT) {
            realm = jwtRealm
            authSchemes(SCHEME_BEARER, SCHEME_DPOP)
            verifier(accessTokenVerifier)
            validate { credential ->
                validateAccessCredential(
                    call = this,
                    credential = credential,
                    accessTokenSessionValidator = accessTokenSessionValidator,
                    dpopVerifier = dpopPolicy.verifier(),
                    isDpopRequired = dpopPolicy.isDpopRequired(),
                )
            }
            challenge { _, _ ->
                if (!call.attributes.contains(ALLOW_ANONYMOUS_JWT_FALLBACK_KEY)) {
                    respondAuthChallenge(call = call, jwtRealm = jwtRealm)
                }
            }
        }
    }
}

private suspend inline fun <reified T : Any> resolveOptionalSecurityDependency(
    app: Application,
    isProductionHardened: Boolean,
): T? =
    if (isProductionHardened) {
        app.dependencies.resolve<T>()
    } else {
        runSuspendCatching { app.dependencies.resolve<T>() }.getOrNull()
    }

private suspend fun validateAccessCredential(
    call: ApplicationCall,
    credential: JWTCredential,
    accessTokenSessionValidator: AccessTokenSessionValidator,
    dpopVerifier: DpopVerifier,
    isDpopRequired: Boolean,
): JWTPrincipal? {
    val claims = extractRequiredAccessClaims(credential.payload) ?: return null
    val authHeader = call.extractAuthorizationSchemeAndToken() ?: return null
    val isBindingValid =
        validateDpopBinding(
            call = call,
            payload = credential.payload,
            authHeader = authHeader,
            dpopVerifier = dpopVerifier,
            isDpopRequired = isDpopRequired,
        )
    if (!isBindingValid) return null
    val isActive =
        accessTokenSessionValidator.isActive(
            userId = claims.userId,
            familyId = claims.familyId,
            expiresAt = claims.expiresAt,
        )
    return if (isActive) JWTPrincipal(credential.payload) else null
}

private fun extractRequiredAccessClaims(payload: Payload): RequiredAccessClaims? {
    val userId = payload.getClaim(CLAIM_USER_ID).asLong()
    val tokenType = payload.getClaim(CLAIM_TOKEN_TYPE).asString()
    val familyId = payload.getClaim(CLAIM_TOKEN_FAMILY_ID).asString()?.takeIf(String::isNotBlank)
    val expiresAt = payload.expiresAt?.toInstant()
    val isValid =
        userId != null &&
            tokenType == TOKEN_TYPE_ACCESS &&
            familyId != null &&
            expiresAt != null
    return if (isValid) {
        RequiredAccessClaims(userId = userId, familyId = familyId, expiresAt = expiresAt)
    } else {
        null
    }
}

private fun extractCnfClaim(payload: Payload): CnfClaimExtraction {
    val cnfClaim = payload.getClaim(CLAIM_CNF)
    if (cnfClaim.isMissing || cnfClaim.isNull) return CnfClaimExtraction.Absent
    val cnfMap: Map<String, Any?> = cnfClaim.asMap() ?: return CnfClaimExtraction.Malformed
    val rawJkt = if (cnfMap.keys == EXPECTED_CNF_KEYS) cnfMap[CLAIM_JKT] as? String else null
    val isValidJkt = rawJkt != null && rawJkt.isNotBlank() && rawJkt.none(Char::isISOControl)
    return if (isValidJkt) CnfClaimExtraction.Bound(rawJkt) else CnfClaimExtraction.Malformed
}

private suspend fun validateDpopBinding(
    call: ApplicationCall,
    payload: Payload,
    authHeader: AuthorizationHeader,
    dpopVerifier: DpopVerifier,
    isDpopRequired: Boolean,
): Boolean =
    when (val cnf = extractCnfClaim(payload)) {
        CnfClaimExtraction.Malformed -> {
            false
        }

        is CnfClaimExtraction.Bound -> {
            verifyBoundDpopRequest(
                call = call,
                expectedJkt = cnf.jkt,
                authHeader = authHeader,
                dpopVerifier = dpopVerifier,
            )
        }

        CnfClaimExtraction.Absent -> {
            call.verifyUnboundRequest(scheme = authHeader.scheme, isDpopRequired = isDpopRequired)
        }
    }

private suspend fun verifyBoundDpopRequest(
    call: ApplicationCall,
    expectedJkt: String,
    authHeader: AuthorizationHeader,
    dpopVerifier: DpopVerifier,
): Boolean {
    if (!authHeader.scheme.equals(SCHEME_DPOP, ignoreCase = true)) {
        call.attributes.put(DPOP_AUTH_CHALLENGE_ATTRIBUTE, DpopChallengeOutcome.InvalidProof)
        return false
    }
    val extraction = call.extractSingleDpopHeaderOrError()
    if (extraction !is DpopHeaderExtraction.Present) {
        call.attributes.put(DPOP_AUTH_CHALLENGE_ATTRIBUTE, DpopChallengeOutcome.InvalidProof)
        return false
    }
    val context =
        DpopProofContext(
            httpMethod = call.request.httpMethod.value,
            canonicalHttpUri = call.canonicalDpopHtu(),
            accessToken = authHeader.rawToken,
            expectedJkt = expectedJkt,
        )
    return when (dpopVerifier.verify(extraction.raw, context)) {
        is DpopValidationResult.Valid -> {
            true
        }

        is DpopValidationResult.Invalid -> {
            call.attributes.put(DPOP_AUTH_CHALLENGE_ATTRIBUTE, DpopChallengeOutcome.InvalidProof)
            false
        }

        DpopValidationResult.ReplayStoreUnavailable -> {
            call.attributes.put(DPOP_AUTH_CHALLENGE_ATTRIBUTE, DpopChallengeOutcome.ReplayStoreUnavailable)
            false
        }
    }
}

private fun ApplicationCall.verifyUnboundRequest(
    scheme: String,
    isDpopRequired: Boolean,
): Boolean =
    when {
        scheme.equals(SCHEME_DPOP, ignoreCase = true) -> {
            attributes.put(DPOP_AUTH_CHALLENGE_ATTRIBUTE, DpopChallengeOutcome.InvalidProof)
            false
        }

        isDpopRequired -> {
            attributes.put(DPOP_AUTH_CHALLENGE_ATTRIBUTE, DpopChallengeOutcome.DpopRequired)
            false
        }

        else -> {
            scheme.equals(SCHEME_BEARER, ignoreCase = true)
        }
    }

private suspend fun respondAuthChallenge(
    call: ApplicationCall,
    jwtRealm: String,
) {
    when (val outcome = call.attributes.getOrNull(DPOP_AUTH_CHALLENGE_ATTRIBUTE)) {
        DpopChallengeOutcome.ReplayStoreUnavailable -> {
            call.response.headers.append(HttpHeaders.RetryAfter, DPOP_RETRY_AFTER_SECONDS)
            call.respondProblem(
                status = HttpStatusCode.ServiceUnavailable,
                code = "DPOP_REPLAY_STORE_UNAVAILABLE",
                detail = "DPoP replay verification is temporarily unavailable",
            )
        }

        DpopChallengeOutcome.InvalidProof, DpopChallengeOutcome.DpopRequired -> {
            val detail =
                if (outcome is DpopChallengeOutcome.DpopRequired) {
                    "DPoP proof is required for authentication"
                } else {
                    "DPoP proof is missing, invalid, or does not match the access token"
                }
            val challengeHeader =
                """DPoP realm="$jwtRealm", error="invalid_dpop_proof", algs="ES256 EdDSA""""
            call.response.headers.append(HttpHeaders.WWWAuthenticate, challengeHeader)
            call.respondProblem(
                status = HttpStatusCode.Unauthorized,
                code = "INVALID_DPOP_PROOF",
                detail = detail,
            )
        }

        null -> {
            respondJwtChallenge(call = call, jwtRealm = jwtRealm)
        }
    }
}

private suspend fun respondJwtChallenge(
    call: ApplicationCall,
    jwtRealm: String,
) {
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
