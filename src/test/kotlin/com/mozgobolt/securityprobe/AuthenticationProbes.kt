/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.securityprobe

import com.mozgobolt.loadtest.forwardedFor
import io.ktor.client.HttpClient
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds

private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_CONFLICT = 409
private const val EVIL_ORIGIN = "https://evil.example"
private val base64Url = Base64.getUrlEncoder().withoutPadding()

// The SSE route re-checks session liveness every 30s (AccessTokenSessionStreamGuard); allow one
// extra cycle of slack before concluding a still-open stream never noticed the revocation.
private val SSE_REVOCATION_WAIT = 40.seconds

/**
 * Checks that only a correctly signed, well-formed, unexpired access token for an active session
 * is ever honored — OWASP API2:2023 (Broken Authentication). Every expectation here is the stated
 * contract (JWT verification pinned to one algorithm, refresh-token-reuse revokes the whole
 * family per CLAUDE.md) checked by sending the tampered artifact over the wire, not by reading how
 * the handler is implemented.
 */
internal suspend fun authenticationProbes(
    api: ProbeApi,
    sseHttp: HttpClient,
    baseUrl: String,
    accounts: ProbeAccountFactory,
): List<ProbeOutcome> =
    basicAuthenticationProbes(api, accounts) +
        sessionRevocationProbes(api, sseHttp, baseUrl, accounts) +
        webCookieTransportProbes(api, accounts)

private suspend fun basicAuthenticationProbes(
    api: ProbeApi,
    accounts: ProbeAccountFactory,
): List<ProbeOutcome> =
    listOf(
        probe(
            ProbeCategory.BROKEN_AUTHENTICATION,
            "a protected endpoint rejects a request with no Authorization header",
            "no Authorization header -> 401",
        ) {
            expectUnauthorized(api.get("/api/v1/auth/me"))
        },
        probe(
            ProbeCategory.BROKEN_AUTHENTICATION,
            "a protected endpoint rejects a malformed Authorization header",
            "Authorization: not-a-bearer-token -> 401",
        ) {
            expectUnauthorized(api.get("/api/v1/auth/me", headers = mapOf("Authorization" to "not-a-bearer-token")))
        },
        probe(
            ProbeCategory.BROKEN_AUTHENTICATION,
            "a token with a tampered signature is rejected",
            "flipping the last character of a valid token's signature -> 401",
        ) {
            val account = accounts.register("BUYER")
            expectUnauthorized(api.get("/api/v1/auth/me", accessToken = account.accessToken.withTamperedSignature()))
        },
        probe(
            ProbeCategory.BROKEN_AUTHENTICATION,
            "an 'alg: none' forged token is rejected",
            "a token whose header claims alg=none and carries no signature -> 401 (classic JWT alg-confusion forgery)",
        ) {
            val account = accounts.register("BUYER")
            val forged = account.accessToken.rebuiltAsUnsignedAlgNoneForgery()
            expectUnauthorized(api.get("/api/v1/auth/me", accessToken = forged))
        },
        probe(
            ProbeCategory.BROKEN_AUTHENTICATION,
            "a token re-signed with a commonly guessed secret is rejected",
            "re-signing a real token's claims with a short list of well-known default/placeholder HMAC secrets -> 401",
        ) {
            val account = accounts.register("BUYER")
            val stillRejected =
                COMMONLY_GUESSED_SECRETS.all { guess ->
                    api.get("/api/v1/auth/me", accessToken = account.accessToken.reSignedWith(guess)).status ==
                        HTTP_UNAUTHORIZED
                }
            if (stillRejected) pass() else fail("a token forged with a commonly guessed secret was accepted")
        },
        probe(
            ProbeCategory.BROKEN_AUTHENTICATION,
            "a token with a mutated JOSE kid header fails signature verification",
            "rewriting the JOSE header kid without the private key breaks signature integrity -> 401 " +
                "(trusted-key kid dispatch is verified in WycheproofCryptoVectorsTest)",
        ) {
            val account = accounts.register("BUYER")
            val forged = account.accessToken.withReplacedHeaderClaim("kid", "unknown-kid-probe")
            expectUnauthorized(api.get("/api/v1/auth/me", accessToken = forged))
        },
        probe(
            ProbeCategory.BROKEN_AUTHENTICATION,
            "a token with a mutated JOSE typ header or refresh token used as Bearer access token is rejected",
            "mutated JOSE typ header fails integrity check -> 401 and raw refresh token as Bearer -> 401 " +
                "(typ claim enforcement on valid signatures is verified in WycheproofCryptoVectorsTest)",
        ) {
            val account = accounts.register("BUYER")
            val wrongTyp = account.accessToken.withReplacedHeaderClaim("typ", "rt+jwt")
            val wrongTypResponse = api.get("/api/v1/auth/me", accessToken = wrongTyp)
            if (wrongTypResponse.status != HTTP_UNAUTHORIZED) {
                return@probe fail("wrong typ token was not rejected: HTTP ${wrongTypResponse.status}")
            }
            expectUnauthorized(api.get("/api/v1/auth/me", accessToken = account.refreshToken))
        },
    )

private suspend fun sessionRevocationProbes(
    api: ProbeApi,
    sseHttp: HttpClient,
    baseUrl: String,
    accounts: ProbeAccountFactory,
): List<ProbeOutcome> =
    listOf(
        refreshTokenReuseFamilyRevocationProbe(api, accounts),
        probe(
            ProbeCategory.BROKEN_AUTHENTICATION,
            "a logged-out-everywhere session's live-map stream stops delivering within its recheck window",
            "GET /vehicle-tracking/live stays open across /auth/logout-all only until the stream's own " +
                "~30s session-liveness recheck notices the revoked family, then it closes",
        ) {
            val account = accounts.register("BUYER")
            val endState =
                watchLiveMap(
                    http = sseHttp,
                    baseUrl = baseUrl,
                    accessToken = account.accessToken,
                    latitude = 0.0,
                    longitude = 0.0,
                    radiusKm = 1.0,
                    watchFor = SSE_REVOCATION_WAIT,
                ) {
                    val logoutAll =
                        api.postJson(
                            "/api/v1/auth/logout-all",
                            json = "{}",
                            accessToken = account.accessToken,
                        )
                    check(logoutAll.status == HttpStatusCode.NoContent.value) {
                        "logout-all itself failed: HTTP ${logoutAll.status} ${logoutAll.body}"
                    }
                }
            if (endState == SseEndState.CLOSED) {
                pass()
            } else {
                fail("the live-map stream was still open ${SSE_REVOCATION_WAIT.inWholeSeconds}s after logout-all")
            }
        },
        concurrentRefreshRaceProbe(api, accounts),
    )

private suspend fun refreshTokenReuseFamilyRevocationProbe(
    api: ProbeApi,
    accounts: ProbeAccountFactory,
): ProbeOutcome =
    probe(
        ProbeCategory.BROKEN_AUTHENTICATION,
        "refresh-token reuse revokes the whole token family, not just the reused token",
        "reusing an already-rotated refresh token -> 401 TOKEN_REUSE_DETECTED, and the legitimately " +
            "rotated replacement issued just before the reuse is also invalidated (CLAUDE.md: " +
            "'Refresh-token reuse invalidates the whole family')",
    ) {
        val account = accounts.register("BUYER")
        val rotatedRefreshToken =
            rotateRefreshOrNull(api, account.refreshToken)
                ?: return@probe fail("the first, legitimate refresh failed")
        val latestRefreshToken =
            rotateRefreshOrNull(api, rotatedRefreshToken)
                ?: return@probe fail("the second, legitimate refresh failed")

        val reuseResponse = api.postJson("/api/v1/auth/refresh", refreshBody(account.refreshToken))
        if (reuseResponse.status != HTTP_UNAUTHORIZED) {
            return@probe fail(
                "reusing the old refresh token was not rejected: HTTP ${reuseResponse.status} ${reuseResponse.body}",
            )
        }
        val replacementResponse = api.postJson("/api/v1/auth/refresh", refreshBody(latestRefreshToken))
        if (replacementResponse.status == HttpStatusCode.OK.value) {
            fail("the family's legitimately rotated replacement token still worked after a reuse was detected")
        } else {
            pass()
        }
    }

private suspend fun rotateRefreshOrNull(
    api: ProbeApi,
    refreshToken: String,
    headers: Map<String, String> = emptyMap(),
): String? {
    val response = api.postJson("/api/v1/auth/refresh", refreshBody(refreshToken), headers = headers)
    if (response.status != HttpStatusCode.OK.value) return null
    return response.stringField("refreshToken")
}

private suspend fun runParallelRefreshPair(
    api: ProbeApi,
    refreshToken: String,
): List<ProbeResponse> =
    coroutineScope {
        (1..2)
            .map {
                async {
                    api.postJson(
                        "/api/v1/auth/refresh",
                        refreshBody(refreshToken),
                        headers = mapOf("X-Forwarded-For" to forwardedFor(nextOneOffAuthClientAddress())),
                    )
                }
            }.awaitAll()
    }

private fun extractConcurrentWinnerOrNull(raceResponses: List<ProbeResponse>): String? {
    val statuses = raceResponses.map { it.status }.sorted()
    if (statuses != listOf(HttpStatusCode.OK.value, HTTP_CONFLICT)) return null
    val conflict = raceResponses.single { it.status == HTTP_CONFLICT }
    if (conflict.stringField("code") != "REFRESH_ALREADY_ROTATED") return null
    return raceResponses.single { it.status == HttpStatusCode.OK.value }.stringField("refreshToken")
}

private suspend fun concurrentRefreshRaceProbe(
    api: ProbeApi,
    accounts: ProbeAccountFactory,
): ProbeOutcome =
    probe(
        ProbeCategory.BROKEN_AUTHENTICATION,
        "concurrent refresh-token race returns 200 + 409 without wiping successor, " +
            "and replay after successor rotation wipes family",
        "2 parallel POST /auth/refresh with same token -> one 200 & one 409 REFRESH_ALREADY_ROTATED; " +
            "successor still rotates -> 200; replay of original after successor rotation -> 401 & family revoked",
    ) {
        val account = accounts.register("BUYER")
        val raceResponses = runParallelRefreshPair(api, account.refreshToken)
        val rotatedRefreshToken =
            extractConcurrentWinnerOrNull(raceResponses)
                ?: return@probe fail("concurrent refresh race did not return valid 200 + 409 REFRESH_ALREADY_ROTATED")
        val secondRefreshToken =
            rotateRefreshOrNull(
                api = api,
                refreshToken = rotatedRefreshToken,
                headers = mapOf("X-Forwarded-For" to forwardedFor(nextOneOffAuthClientAddress())),
            ) ?: return@probe fail("concurrent 409 wiped active successor token")
        val reuseResponse =
            api.postJson(
                "/api/v1/auth/refresh",
                refreshBody(account.refreshToken),
                headers = mapOf("X-Forwarded-For" to forwardedFor(nextOneOffAuthClientAddress())),
            )
        if (reuseResponse.status != HTTP_UNAUTHORIZED) {
            return@probe fail(
                "replay after successor rotation was not rejected with 401: HTTP ${reuseResponse.status}",
            )
        }
        val replacementResponse =
            api.postJson(
                "/api/v1/auth/refresh",
                refreshBody(secondRefreshToken),
                headers = mapOf("X-Forwarded-For" to forwardedFor(nextOneOffAuthClientAddress())),
            )
        if (replacementResponse.status == HTTP_UNAUTHORIZED) {
            pass()
        } else {
            fail(
                "expected 401 for active replacement token after post-rotation reuse, " +
                    "got HTTP ${replacementResponse.status}",
            )
        }
    }

private suspend fun webCookieTransportProbes(
    api: ProbeApi,
    accounts: ProbeAccountFactory,
): List<ProbeOutcome> =
    listOf(
        probe(
            ProbeCategory.BROKEN_AUTHENTICATION,
            "opt-in cookie transport sets hardened __Host-refresh_token cookie and blocks cross-origin refresh",
            "POST /auth/login with X-Auth-Transport: cookie sets HttpOnly SameSite=Strict Path=/ " +
                "__Host-refresh_token; cross-origin POST /auth/refresh with cookie + evil Origin -> 403",
        ) {
            val account = accounts.register("BUYER")
            val loginHeaders =
                mapOf(
                    "X-Auth-Transport" to "cookie",
                    "X-Forwarded-For" to forwardedFor(nextOneOffAuthClientAddress()),
                )
            val loginResponse =
                api.postJson(
                    "/api/v1/auth/login",
                    json =
                        JsonObject(
                            mapOf(
                                "email" to JsonPrimitive(account.email),
                                "password" to JsonPrimitive(account.password),
                            ),
                        ).toString(),
                    headers = loginHeaders,
                )
            if (loginResponse.status != HttpStatusCode.OK.value) {
                return@probe fail("cookie login failed: HTTP ${loginResponse.status} ${loginResponse.body}")
            }
            val setCookie =
                loginResponse.headerIgnoreCase("Set-Cookie")
                    ?: return@probe fail("login with X-Auth-Transport: cookie did not emit Set-Cookie")
            val cookieError = validateHostRefreshCookieHeader(setCookie)
            if (cookieError != null) return@probe fail(cookieError)

            val cookieValue = extractCookieValue(setCookie, "__Host-refresh_token")
            val crossOriginRefresh =
                api.postJson(
                    "/api/v1/auth/refresh",
                    json = "{}",
                    headers =
                        mapOf(
                            "Cookie" to "__Host-refresh_token=$cookieValue",
                            "Origin" to EVIL_ORIGIN,
                            "X-Forwarded-For" to forwardedFor(nextOneOffAuthClientAddress()),
                        ),
                )
            if (crossOriginRefresh.status == HTTP_FORBIDDEN) {
                pass()
            } else {
                fail("expected 403 on cross-origin cookie refresh, got HTTP ${crossOriginRefresh.status}")
            }
        },
    )

private fun validateHostRefreshCookieHeader(setCookie: String): String? {
    val lowered = setCookie.lowercase()
    val missingAttrs =
        listOf("httponly", "samesite=strict", "path=/", "secure")
            .filterNot { attr -> attr in lowered }
    return when {
        "__Host-refresh_token=" !in setCookie -> "Set-Cookie missing __Host-refresh_token prefix: $setCookie"
        "domain=" in lowered -> "Set-Cookie must not include Domain on __Host- cookie: $setCookie"
        missingAttrs.isNotEmpty() -> "Set-Cookie missing attributes $missingAttrs: $setCookie"
        else -> null
    }
}

private fun extractCookieValue(
    setCookie: String,
    cookieName: String,
): String =
    setCookie
        .substringAfter("$cookieName=", "")
        .substringBefore(';')
        .trim()

private fun expectUnauthorized(response: ProbeResponse): ProbeCheckResult =
    if (response.status ==
        HTTP_UNAUTHORIZED
    ) {
        pass()
    } else {
        fail("expected 401, got HTTP ${response.status} ${response.body}")
    }

private fun refreshBody(refreshToken: String): String =
    JsonObject(mapOf("refreshToken" to JsonPrimitive(refreshToken))).toString()

private fun String.withTamperedSignature(): String {
    val parts = split('.')
    val signature = parts[2]
    val flipped = signature.dropLast(1) + if (signature.last() == 'A') 'B' else 'A'
    return "${parts[0]}.${parts[1]}.$flipped"
}

private fun String.withReplacedHeaderClaim(
    claim: String,
    value: String,
): String {
    val parts = split('.')
    val headerJson = base64UrlDecode(parts[0])
    val updatedHeader =
        JsonObject(
            Json.parseToJsonElement(headerJson).jsonObject.toMutableMap().apply {
                put(claim, JsonPrimitive(value))
            },
        ).toString()
    val encodedHeader = base64Url.encodeToString(updatedHeader.toByteArray())
    return "$encodedHeader.${parts[1]}.${parts[2]}"
}

private fun base64UrlDecode(encoded: String): String {
    val padding = "=".repeat((4 - encoded.length % 4) % 4)
    return Base64
        .getUrlDecoder()
        .decode(encoded + padding)
        .decodeToString()
}

private fun String.rebuiltAsUnsignedAlgNoneForgery(): String {
    val payload = split('.')[1]
    val noneHeader = base64Url.encodeToString("""{"alg":"none","typ":"JWT"}""".toByteArray())
    return "$noneHeader.$payload."
}

private fun String.reSignedWith(secret: String): String {
    val parts = split('.')
    val signingInput = "${parts[0]}.${parts[1]}"
    val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
    val signature = base64Url.encodeToString(mac.doFinal(signingInput.toByteArray()))
    return "$signingInput.$signature"
}

private val COMMONLY_GUESSED_SECRETS =
    listOf("secret", "changeme", "password", "jwt-secret", "your-256-bit-secret")
