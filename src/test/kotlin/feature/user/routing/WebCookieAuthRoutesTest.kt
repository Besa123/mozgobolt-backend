/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.data.security.DpopProofVerifier
import com.mozgobolt.core.data.security.InMemoryDpopReplayCache
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.modules.plugin.LocalRateLimitBackend
import com.mozgobolt.core.modules.plugin.configureContentNegotiation
import com.mozgobolt.core.modules.plugin.configureRateLimit
import com.mozgobolt.core.modules.plugin.configureStatusPages
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.testTokenManager
import com.mozgobolt.feature.user.domain.model.AccountDeletionError
import com.mozgobolt.feature.user.domain.model.AuthResponse
import com.mozgobolt.feature.user.domain.model.RefreshError
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebCookieAuthRoutesTest {
    @Test
    fun `login with X-Auth-Transport cookie emits hardened __Host-refresh_token cookie and omits refreshToken`() =
        testApplication {
            configureTestEnvironment()
            val runtimeAccess = "at-${UUID.randomUUID()}"
            val runtimeRefresh = "rt-${UUID.randomUUID()}"
            val userService =
                FakeUserService().apply {
                    signInResult =
                        AppResult.Success(AuthResponse(accessToken = runtimeAccess, refreshToken = runtimeRefresh))
                }
            application { installAuthRoutesTestApp(userService) }

            val response =
                postJson(AuthPaths.LOGIN, runtimeLoginBody()) {
                    header("X-Auth-Transport", "cookie")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(runtimeAccess, json["accessToken"]?.jsonPrimitive?.content)
            val refreshElement = json["refreshToken"]
            assertTrue(refreshElement == null || refreshElement is JsonNull)

            val setCookie = assertNotNull(response.headers[HttpHeaders.SetCookie])
            assertHardenedRefreshCookie(setCookie, expectedValue = runtimeRefresh)
        }

    @Test
    fun `login without X-Auth-Transport cookie keeps native JSON tokens and sets no cookie`() =
        testApplication {
            configureTestEnvironment()
            val runtimeAccess = "at-${UUID.randomUUID()}"
            val runtimeRefresh = "rt-${UUID.randomUUID()}"
            val userService =
                FakeUserService().apply {
                    signInResult =
                        AppResult.Success(AuthResponse(accessToken = runtimeAccess, refreshToken = runtimeRefresh))
                }
            application { installAuthRoutesTestApp(userService) }

            val response = postJson(AuthPaths.LOGIN, runtimeLoginBody())

            assertEquals(HttpStatusCode.OK, response.status)
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(runtimeAccess, json["accessToken"]?.jsonPrimitive?.content)
            assertEquals(runtimeRefresh, json["refreshToken"]?.jsonPrimitive?.content)
            assertNull(response.headers[HttpHeaders.SetCookie])
        }

    @Test
    fun `cookie refresh with matching Origin and empty body rotates __Host-refresh_token cookie`() =
        testApplication {
            configureTestEnvironment(corsAllowedHosts = "app.example.com")
            val oldRefresh = "old-rt-${UUID.randomUUID()}"
            val newAccess = "new-at-${UUID.randomUUID()}"
            val newRefresh = "new-rt-${UUID.randomUUID()}"
            val userService =
                FakeUserService().apply {
                    refreshTokenResult =
                        AppResult.Success(AuthResponse(accessToken = newAccess, refreshToken = newRefresh))
                }
            application { installAuthRoutesTestApp(userService) }

            val response =
                client.post(AuthPaths.REFRESH) {
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$oldRefresh")
                    header(HttpHeaders.Origin, "https://app.example.com")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(listOf(oldRefresh), userService.refreshTokenCalls)
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(newAccess, json["accessToken"]?.jsonPrimitive?.content)
            val refreshElement = json["refreshToken"]
            assertTrue(refreshElement == null || refreshElement is JsonNull)

            val setCookie = assertNotNull(response.headers[HttpHeaders.SetCookie])
            assertHardenedRefreshCookie(setCookie, expectedValue = newRefresh)
        }

    @Test
    fun `cookie refresh with cross-site Origin or Sec-Fetch-Site is rejected with 403 CSRF_REJECTED`() =
        testApplication {
            configureTestEnvironment(corsAllowedHosts = "app.example.com")
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }
            val cookieToken = "rt-${UUID.randomUUID()}"

            val evilOriginResponse =
                client.post(AuthPaths.REFRESH) {
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$cookieToken")
                    header(HttpHeaders.Origin, "https://evil.example")
                }
            assertEquals(HttpStatusCode.Forbidden, evilOriginResponse.status)

            val crossSiteFetchResponse =
                client.post(AuthPaths.REFRESH) {
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$cookieToken")
                    header("Sec-Fetch-Site", "cross-site")
                }
            assertEquals(HttpStatusCode.Forbidden, crossSiteFetchResponse.status)
            assertEquals("CSRF_REJECTED", crossSiteFetchResponse.errorBody().code)

            val sameSiteFetchResponse =
                client.post(AuthPaths.REFRESH) {
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$cookieToken")
                    header("Sec-Fetch-Site", "same-site")
                }
            assertEquals(HttpStatusCode.Forbidden, sameSiteFetchResponse.status)
            assertEquals("CSRF_REJECTED", sameSiteFetchResponse.errorBody().code)
            assertEquals(emptyList(), userService.refreshTokenCalls)
        }

    @Test
    fun `route-level cookie refresh enforces exact scheme host port and accepts uppercase host`() =
        testApplication {
            configureTestEnvironment(corsAllowedHosts = "app.example.com")
            val oldRefresh = "old-rt-${UUID.randomUUID()}"
            val newAccess = "new-at-${UUID.randomUUID()}"
            val newRefresh = "new-rt-${UUID.randomUUID()}"
            val userService =
                FakeUserService().apply {
                    refreshTokenResult =
                        AppResult.Success(AuthResponse(accessToken = newAccess, refreshToken = newRefresh))
                }
            application {
                install(Authentication) {
                    jwt("auth-jwt") {
                        verifier((testTokenManager() as JwtTokenManager).accessTokenVerifier)
                        validate { null }
                    }
                }
                configureContentNegotiation()
                configureRateLimit(LocalRateLimitBackend())
                configureStatusPages()
                routing {
                    apiV1 {
                        authRoutes(
                            userService = userService,
                            userSessionService = FakeUserSessionService(),
                            idempotencyStore = FakeIdempotencyStore(),
                            preparedAccountOperations = userService,
                            dpopVerifier = DpopProofVerifier(InMemoryDpopReplayCache()),
                            allowedOriginHosts = setOf("app.example.com"),
                        )
                    }
                }
            }

            val rejectedOrigins =
                listOf(
                    "https://evil.example",
                    "null",
                    "https://app.example.com:8443",
                    "https://sub.app.example.com",
                )
            for (badOrigin in rejectedOrigins) {
                val rejected =
                    client.post(AuthPaths.REFRESH) {
                        header(HttpHeaders.Cookie, "__Host-refresh_token=$oldRefresh")
                        header(HttpHeaders.Origin, badOrigin)
                    }
                assertEquals(HttpStatusCode.Forbidden, rejected.status, "Expected 403 for Origin=$badOrigin")
                assertEquals("CSRF_REJECTED", rejected.errorBody().code)
            }
            assertEquals(emptyList(), userService.refreshTokenCalls)

            val uppercaseResponse =
                client.post(AuthPaths.REFRESH) {
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$oldRefresh")
                    header(HttpHeaders.Origin, "https://APP.EXAMPLE.COM")
                }
            assertEquals(HttpStatusCode.OK, uppercaseResponse.status)
            assertEquals(listOf(oldRefresh), userService.refreshTokenCalls)
            assertHardenedRefreshCookie(
                assertNotNull(uppercaseResponse.headers[HttpHeaders.SetCookie]),
                expectedValue = newRefresh,
            )
        }

    @Test
    fun `logout clears __Host-refresh_token only when cookie matches revoked family or no cookie with header`() =
        testApplication {
            configureTestEnvironment()
            val userSessionService = FakeUserSessionService()
            val revokedFamily = "fam-${UUID.randomUUID()}"
            val newerFamily = "fam-${UUID.randomUUID()}"
            val matchingCookie = "rt-${UUID.randomUUID()}"
            val newerSessionCookie = "rt-${UUID.randomUUID()}"
            val otherUserCookie = "rt-${UUID.randomUUID()}"
            userSessionService.refreshTokenFamilyByUserAndToken[7L to matchingCookie] = revokedFamily
            userSessionService.refreshTokenFamilyByUserAndToken[7L to newerSessionCookie] = newerFamily
            userSessionService.refreshTokenFamilyByUserAndToken[99L to otherUserCookie] = revokedFamily
            application { installAuthRoutesTestApp(userSessionService = userSessionService) }
            val accessToken = testAccessTokenFor(userId = 7L, familyId = revokedFamily)

            val headerOnlyLogout =
                client.post(AuthPaths.LOGOUT) {
                    bearerAuth(accessToken)
                    header("X-Auth-Transport", "cookie")
                }
            assertEquals(HttpStatusCode.NoContent, headerOnlyLogout.status)
            assertClearedRefreshCookie(assertNotNull(headerOnlyLogout.headers[HttpHeaders.SetCookie]))

            val matchingCookieLogout =
                client.post(AuthPaths.LOGOUT) {
                    bearerAuth(accessToken)
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$matchingCookie")
                }
            assertEquals(HttpStatusCode.NoContent, matchingCookieLogout.status)
            assertClearedRefreshCookie(assertNotNull(matchingCookieLogout.headers[HttpHeaders.SetCookie]))

            // Delayed stale-session revocation carrying a newer session's cookie must preserve the cookie.
            val staleLogoutWithoutHeader =
                client.post(AuthPaths.LOGOUT) {
                    bearerAuth(accessToken)
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$newerSessionCookie")
                }
            assertEquals(HttpStatusCode.NoContent, staleLogoutWithoutHeader.status)
            assertNull(staleLogoutWithoutHeader.headers[HttpHeaders.SetCookie])

            val staleLogoutWithHeader =
                client.post(AuthPaths.LOGOUT) {
                    bearerAuth(accessToken)
                    header("X-Auth-Transport", "cookie")
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$newerSessionCookie")
                }
            assertEquals(HttpStatusCode.NoContent, staleLogoutWithHeader.status)
            assertNull(staleLogoutWithHeader.headers[HttpHeaders.SetCookie])

            // Cookie belonging to another user or unknown token must also be preserved.
            val otherUserCookieLogout =
                client.post(AuthPaths.LOGOUT) {
                    bearerAuth(accessToken)
                    header("X-Auth-Transport", "cookie")
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$otherUserCookie")
                }
            assertEquals(HttpStatusCode.NoContent, otherUserCookieLogout.status)
            assertNull(otherUserCookieLogout.headers[HttpHeaders.SetCookie])

            val unknownCookieLogout =
                client.post(AuthPaths.LOGOUT) {
                    bearerAuth(accessToken)
                    header(HttpHeaders.Cookie, "__Host-refresh_token=rt-${UUID.randomUUID()}")
                }
            assertEquals(HttpStatusCode.NoContent, unknownCookieLogout.status)
            assertNull(unknownCookieLogout.headers[HttpHeaders.SetCookie])
        }

    @Test
    fun `cookie refresh without Origin or Sec-Fetch-Site fails closed with 403 CSRF_REJECTED`() =
        testApplication {
            configureTestEnvironment(corsAllowedHosts = "app.example.com")
            val userService = FakeUserService()
            application { installAuthRoutesTestApp(userService) }

            val response =
                client.post(AuthPaths.REFRESH) {
                    header(HttpHeaders.Cookie, "__Host-refresh_token=rt-${UUID.randomUUID()}")
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("CSRF_REJECTED", response.errorBody().code)
            assertEquals(emptyList(), userService.refreshTokenCalls)
        }

    @Test
    fun `cookie refresh with Sec-Fetch-Site same-origin and no Origin succeeds and clears cookie on reuse error`() =
        testApplication {
            configureTestEnvironment(corsAllowedHosts = "app.example.com")
            val oldRefresh = "old-rt-${UUID.randomUUID()}"
            val newAccess = "new-at-${UUID.randomUUID()}"
            val newRefresh = "new-rt-${UUID.randomUUID()}"
            val userService =
                FakeUserService().apply {
                    refreshTokenResult =
                        AppResult.Success(AuthResponse(accessToken = newAccess, refreshToken = newRefresh))
                }
            application { installAuthRoutesTestApp(userService) }

            val okResponse =
                client.post(AuthPaths.REFRESH) {
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$oldRefresh")
                    header("Sec-Fetch-Site", "same-origin")
                }
            assertEquals(HttpStatusCode.OK, okResponse.status)
            assertHardenedRefreshCookie(
                assertNotNull(okResponse.headers[HttpHeaders.SetCookie]),
                expectedValue = newRefresh,
            )

            userService.refreshTokenResult = AppResult.Error(RefreshError.TOKEN_REUSE_DETECTED)
            val reuseResponse =
                client.post(AuthPaths.REFRESH) {
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$oldRefresh")
                    header("Sec-Fetch-Site", "same-origin")
                }
            assertEquals(HttpStatusCode.Unauthorized, reuseResponse.status)
            assertEquals("TOKEN_REUSE_DETECTED", reuseResponse.errorBody().code)
            assertClearedRefreshCookie(assertNotNull(reuseResponse.headers[HttpHeaders.SetCookie]))
        }

    @Test
    fun `logout-all clears __Host-refresh_token when owned by caller and preserves another user cookie`() =
        testApplication {
            configureTestEnvironment()
            val userSessionService = FakeUserSessionService()
            val ownCookie = "rt-${UUID.randomUUID()}"
            val otherUserCookie = "rt-${UUID.randomUUID()}"
            userSessionService.refreshTokenFamilyByUserAndToken[9L to ownCookie] = "fam-${UUID.randomUUID()}"
            userSessionService.refreshTokenFamilyByUserAndToken[10L to otherUserCookie] = "fam-${UUID.randomUUID()}"
            application { installAuthRoutesTestApp(userSessionService = userSessionService) }
            val accessToken = testAccessTokenFor(userId = 9L, familyId = "fam-${UUID.randomUUID()}")

            val ownCookieResponse =
                client.post(AuthPaths.LOGOUT_ALL) {
                    bearerAuth(accessToken)
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$ownCookie")
                }
            assertEquals(HttpStatusCode.NoContent, ownCookieResponse.status)
            assertClearedRefreshCookie(assertNotNull(ownCookieResponse.headers[HttpHeaders.SetCookie]))

            val otherUserCookieResponse =
                client.post(AuthPaths.LOGOUT_ALL) {
                    bearerAuth(accessToken)
                    header("X-Auth-Transport", "cookie")
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$otherUserCookie")
                }
            assertEquals(HttpStatusCode.NoContent, otherUserCookieResponse.status)
            assertNull(otherUserCookieResponse.headers[HttpHeaders.SetCookie])
        }

    @Test
    fun `delete-account clears owned cookie on 204 and preserves other-user cookie or on error`() =
        testApplication {
            configureTestEnvironment()
            val userSessionService = FakeUserSessionService()
            val ownCookie = "rt-${UUID.randomUUID()}"
            val otherUserCookie = "rt-${UUID.randomUUID()}"
            userSessionService.refreshTokenFamilyByUserAndToken[11L to ownCookie] = "fam-${UUID.randomUUID()}"
            userSessionService.refreshTokenFamilyByUserAndToken[12L to otherUserCookie] = "fam-${UUID.randomUUID()}"
            application { installAuthRoutesTestApp(userSessionService = userSessionService) }
            val accessToken = testAccessTokenFor(userId = 11L, familyId = "fam-${UUID.randomUUID()}")
            val password = UUID.randomUUID().toString()

            val headerDeleted =
                client.post(AuthPaths.DELETE_ACCOUNT) {
                    bearerAuth(accessToken)
                    header("X-Auth-Transport", "cookie")
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"$password"}""")
                }
            assertEquals(HttpStatusCode.NoContent, headerDeleted.status)
            assertClearedRefreshCookie(assertNotNull(headerDeleted.headers[HttpHeaders.SetCookie]))

            val cookieDeleted =
                client.post(AuthPaths.DELETE_ACCOUNT) {
                    bearerAuth(accessToken)
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$ownCookie")
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"$password"}""")
                }
            assertEquals(HttpStatusCode.NoContent, cookieDeleted.status)
            assertClearedRefreshCookie(assertNotNull(cookieDeleted.headers[HttpHeaders.SetCookie]))

            val otherUserCookieDeleted =
                client.post(AuthPaths.DELETE_ACCOUNT) {
                    bearerAuth(accessToken)
                    header("X-Auth-Transport", "cookie")
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$otherUserCookie")
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"$password"}""")
                }
            assertEquals(HttpStatusCode.NoContent, otherUserCookieDeleted.status)
            assertNull(otherUserCookieDeleted.headers[HttpHeaders.SetCookie])

            val mobileDeleted =
                client.post(AuthPaths.DELETE_ACCOUNT) {
                    bearerAuth(accessToken)
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"$password"}""")
                }
            assertEquals(HttpStatusCode.NoContent, mobileDeleted.status)
            assertNull(mobileDeleted.headers[HttpHeaders.SetCookie])

            userSessionService.deleteAccountResult = AppResult.Error(AccountDeletionError.INVALID_CREDENTIALS)
            val failedDelete =
                client.post(AuthPaths.DELETE_ACCOUNT) {
                    bearerAuth(accessToken)
                    header("X-Auth-Transport", "cookie")
                    header(HttpHeaders.Cookie, "__Host-refresh_token=$ownCookie")
                    contentType(ContentType.Application.Json)
                    setBody("""{"currentPassword":"$password"}""")
                }
            assertEquals(HttpStatusCode.Unauthorized, failedDelete.status)
            assertNull(failedDelete.headers[HttpHeaders.SetCookie])
        }

    @Test
    fun `cookie refresh on REFRESH_ALREADY_ROTATED returns 409 with Retry-After and preserves cookie`() =
        testApplication {
            configureTestEnvironment(corsAllowedHosts = "app.example.com")
            val userService =
                FakeUserService().apply {
                    refreshTokenResult = AppResult.Error(RefreshError.REFRESH_ALREADY_ROTATED)
                }
            application { installAuthRoutesTestApp(userService) }

            val response =
                client.post(AuthPaths.REFRESH) {
                    header(HttpHeaders.Cookie, "__Host-refresh_token=rt-${UUID.randomUUID()}")
                    header(HttpHeaders.Origin, "https://app.example.com")
                }

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals("REFRESH_ALREADY_ROTATED", response.errorBody().code)
            assertEquals("1", response.headers[HttpHeaders.RetryAfter])
            assertNull(response.headers[HttpHeaders.SetCookie])
        }

    private fun runtimeLoginBody(): String =
        JsonObject(
            mapOf(
                "email" to JsonPrimitive("web-${UUID.randomUUID()}@example.com"),
                "password" to JsonPrimitive("${UUID.randomUUID()}-${UUID.randomUUID()}"),
            ),
        ).toString()

    private fun assertHardenedRefreshCookie(
        setCookie: String,
        expectedValue: String,
    ) {
        val lowered = setCookie.lowercase()
        assertTrue(setCookie.contains("__Host-refresh_token=$expectedValue"), "Unexpected Set-Cookie: $setCookie")
        assertTrue("httponly" in lowered, "Missing HttpOnly in $setCookie")
        assertTrue("samesite=strict" in lowered, "Missing SameSite=Strict in $setCookie")
        assertTrue("path=/" in lowered, "Missing Path=/ in $setCookie")
        assertTrue("secure" in lowered, "Missing Secure in $setCookie")
        assertFalse("domain=" in lowered, "Unexpected Domain attribute on __Host- cookie in $setCookie")
    }

    private fun assertClearedRefreshCookie(setCookie: String) {
        val lowered = setCookie.lowercase()
        assertTrue(setCookie.contains("__Host-refresh_token="), "Missing __Host-refresh_token in $setCookie")
        assertTrue("max-age=0" in lowered, "Missing Max-Age=0 in $setCookie")
        assertTrue("path=/" in lowered, "Missing Path=/ in $setCookie")
        assertTrue("httponly" in lowered, "Missing HttpOnly in $setCookie")
        assertTrue("samesite=strict" in lowered, "Missing SameSite=Strict in $setCookie")
        assertTrue("secure" in lowered, "Missing Secure in $setCookie")
        assertFalse("domain=" in lowered, "Unexpected Domain attribute on __Host- cookie in $setCookie")
    }
}
