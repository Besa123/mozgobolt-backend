/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.routing

import com.auth0.jwt.JWT
import com.mozgobolt.core.TEST_JWT_AUDIENCE
import com.mozgobolt.core.TEST_JWT_ISSUER
import com.mozgobolt.core.TEST_JWT_SECRET
import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.modules.plugin.SSE_VALUE_CACHE_CONTROL
import com.mozgobolt.core.modules.plugin.SseConnectionLimiter
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.testAccessTokenSessionValidator
import com.mozgobolt.core.utility.functions.DEVICE_ID_HEADER
import com.mozgobolt.feature.sync.data.DisabledPubNubSyncService
import com.mozgobolt.feature.sync.domain.PubNubSyncService
import com.mozgobolt.feature.sync.domain.SyncEventHub
import com.mozgobolt.feature.sync.domain.model.PubNubSyncAccess
import com.mozgobolt.feature.sync.domain.model.PubNubSyncError
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncHint
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.sync.service.InMemorySyncEventHub
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class SyncRoutesTest {
    private class FakePubNubSyncService(
        override val enabled: Boolean = true,
    ) : PubNubSyncService {
        var requestedUserId: Long? = null
        var requestedClientUserId: String? = null
        var requestedTtlMinutes: Int? = null
        var issueReadAccessCalls = 0

        override val target: SyncHintDeliveryTarget = SyncHintDeliveryTarget.PUBNUB

        override suspend fun publish(
            userId: Long,
            hint: SyncHint,
        ) = Unit

        override suspend fun issueReadAccess(
            userId: Long,
            clientUserId: String,
            ttlMinutes: Int,
        ): AppResult<PubNubSyncAccess, PubNubSyncError> {
            issueReadAccessCalls++
            requestedUserId = userId
            requestedClientUserId = clientUserId
            requestedTtlMinutes = ttlMinutes
            return AppResult.Success(
                PubNubSyncAccess(
                    subscribeKey = "public-subscribe-key",
                    userId = clientUserId,
                    channel = "sync-private-channel",
                    token = "short-lived-token",
                    ttlMinutes = ttlMinutes,
                ),
            )
        }
    }

    @Test
    fun `get sync without a since param returns everything from the beginning`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSyncService()
            runBlocking { service.recordChange(1, SyncEntityType.VEHICLE, 5, SyncOperation.UPSERT) }
            application { installSyncRoutesTestApp(service) }

            val response = getJson(SyncPaths.since())

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(1, body["events"]?.jsonArray?.size)
            assertEquals(false, body["hasMore"]?.jsonPrimitive?.content?.toBooleanStrict())
        }

    @Test
    fun `get sync without auth returns 401`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSyncService()
            application { installSyncRoutesTestApp(service) }

            val response = getJson(SyncPaths.since(), userId = null)

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    @Test
    fun `PubNub access is scoped to the authenticated user and token family`() =
        testApplication {
            configureTestEnvironment()
            val pubNub = FakePubNubSyncService()
            application {
                installSyncRoutesTestApp(
                    syncService = FakeSyncService(),
                    pubNubSyncService = pubNub,
                )
            }

            val response = getJson(SyncPaths.pubNubAccess(), userId = 7)

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("sync-private-channel", body["channel"]?.jsonPrimitive?.content)
            assertEquals("public-subscribe-key", body["subscribeKey"]?.jsonPrimitive?.content)
            assertEquals("short-lived-token", body["token"]?.jsonPrimitive?.content)
            assertEquals(7L, pubNub.requestedUserId)
            assertTrue(!pubNub.requestedClientUserId.isNullOrBlank())
            assertTrue(checkNotNull(pubNub.requestedTtlMinutes) in 1..5)
        }

    @Test
    fun `PubNub access lifetime is capped by database time when the application clock is ahead`() =
        testApplication {
            configureTestEnvironment()
            val pubNub = FakePubNubSyncService()
            val manager =
                JwtTokenManager(secret = TEST_JWT_SECRET, audience = TEST_JWT_AUDIENCE, issuer = TEST_JWT_ISSUER)
            val accessToken =
                manager.generateAccessToken(
                    userId = 7,
                    role = "BUYER",
                    familyId = "database-clock-family",
                    issuedAt = Instant.now().minus(Duration.ofMinutes(20)),
                )
            val accessTokenExpiresAt = JWT.decode(accessToken).expiresAt.toInstant()
            var databaseNow = accessTokenExpiresAt.minus(Duration.ofMinutes(4)).minusSeconds(30)
            assertTrue(accessTokenExpiresAt.isBefore(Instant.now()))
            val sessionValidator = testAccessTokenSessionValidator { databaseNow }
            application {
                installSyncRoutesTestApp(
                    syncService = FakeSyncService(),
                    accessTokenSessionValidator = sessionValidator,
                    pubNubSyncService = pubNub,
                    jwtClock = Clock.fixed(accessTokenExpiresAt.minusSeconds(10), ZoneOffset.UTC),
                )
            }

            val response =
                getJson(SyncPaths.pubNubAccess(), userId = null) {
                    bearerAuth(accessToken)
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(4, pubNub.requestedTtlMinutes)
            assertEquals(1, pubNub.issueReadAccessCalls)

            databaseNow = accessTokenExpiresAt
            val expiredResponse =
                getJson(SyncPaths.pubNubAccess(), userId = null) {
                    bearerAuth(accessToken)
                }

            assertEquals(HttpStatusCode.Unauthorized, expiredResponse.status)
            assertEquals(4, pubNub.requestedTtlMinutes)
            assertEquals(1, pubNub.issueReadAccessCalls)
        }

    @Test
    fun `PubNub access is denied after its access-token family is revoked`() =
        testApplication {
            configureTestEnvironment()
            val pubNub = FakePubNubSyncService()
            val revokedSessions = AccessTokenSessionValidator { _, _, _ -> null }
            application {
                installSyncRoutesTestApp(
                    syncService = FakeSyncService(),
                    accessTokenSessionValidator = revokedSessions,
                    pubNubSyncService = pubNub,
                )
            }

            val response = getJson(SyncPaths.pubNubAccess(), userId = 7)

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(null, pubNub.requestedUserId)
        }

    @Test
    fun `PubNub access reports disabled transport without exposing a token`() =
        testApplication {
            configureTestEnvironment()
            application { installSyncRoutesTestApp(FakeSyncService()) }

            val response = getJson(SyncPaths.pubNubAccess())

            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertEquals(
                "DISABLED",
                Json
                    .parseToJsonElement(response.bodyAsText())
                    .jsonObject["code"]
                    ?.jsonPrimitive
                    ?.content,
            )
        }

    @Test
    fun `get sync with since only returns events past that cursor`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSyncService()
            runBlocking {
                service.recordChange(1, SyncEntityType.VEHICLE, 1, SyncOperation.UPSERT)
                service.recordChange(1, SyncEntityType.VEHICLE, 2, SyncOperation.UPSERT)
            }
            application { installSyncRoutesTestApp(service) }

            val response = getJson(SyncPaths.since(cursor = 1))

            assertEquals(HttpStatusCode.OK, response.status)
            val events = Json.parseToJsonElement(response.bodyAsText()).jsonObject["events"]!!.jsonArray
            assertEquals(1, events.size)
            assertEquals(2, events[0].jsonObject["entityId"]?.jsonPrimitive?.int)
        }

    @Test
    fun `get sync never returns another user's events`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSyncService()
            runBlocking {
                service.recordChange(1, SyncEntityType.VEHICLE, 1, SyncOperation.UPSERT)
                service.recordChange(2, SyncEntityType.VEHICLE, 2, SyncOperation.UPSERT)
            }
            application { installSyncRoutesTestApp(service) }

            val response = getJson(SyncPaths.since())

            assertEquals(HttpStatusCode.OK, response.status)
            val events = Json.parseToJsonElement(response.bodyAsText()).jsonObject["events"]!!.jsonArray
            assertEquals(1, events.size)
        }

    @Test
    fun `get sync rejects invalid since and limit query params with 400 ProblemDetails`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSyncService()
            runBlocking { service.recordChange(1, SyncEntityType.VEHICLE, 1, SyncOperation.UPSERT) }
            application { installSyncRoutesTestApp(service) }

            listOf(
                "/api/v1/sync?since=-1",
                "/api/v1/sync?since=",
                "/api/v1/sync?since=not-a-number",
                "/api/v1/sync?since=1&since=2",
            ).forEach { invalidUrl ->
                val response = getJson(invalidUrl)
                assertEquals(HttpStatusCode.BadRequest, response.status, "expected 400 for $invalidUrl")
                val problem = Json.decodeFromString<ProblemDetails>(response.bodyAsText())
                assertEquals("INVALID_SYNC_CURSOR", problem.code)
                assertEquals("/since", problem.errors?.singleOrNull()?.pointer)
            }

            listOf(
                "/api/v1/sync?limit=0",
                "/api/v1/sync?limit=-5",
                "/api/v1/sync?limit=",
                "/api/v1/sync?limit=not-a-number",
                "/api/v1/sync?limit=10&limit=20",
            ).forEach { invalidUrl ->
                val response = getJson(invalidUrl)
                assertEquals(HttpStatusCode.BadRequest, response.status, "expected 400 for $invalidUrl")
                val problem = Json.decodeFromString<ProblemDetails>(response.bodyAsText())
                assertEquals("INVALID_SYNC_LIMIT", problem.code)
                assertEquals("/limit", problem.errors?.singleOrNull()?.pointer)
            }

            assertTrue(service.changesSinceCalls.isEmpty())
        }

    @Test
    fun `get sync forwards valid cursor, clamps oversized limit to 500, and reports hasMore`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSyncService()
            runBlocking {
                service.recordChange(7, SyncEntityType.VEHICLE, 1, SyncOperation.UPSERT)
                service.recordChange(7, SyncEntityType.VEHICLE, 2, SyncOperation.UPSERT)
            }
            application { installSyncRoutesTestApp(service) }

            val firstPage =
                getJson(
                    SyncPaths.since(cursor = 0, limit = 1),
                    userId = 7,
                )
            val clamped =
                getJson(
                    "/api/v1/sync?since=0&limit=999",
                    userId = 8,
                )

            assertEquals(HttpStatusCode.OK, firstPage.status)
            val firstBody = Json.parseToJsonElement(firstPage.bodyAsText()).jsonObject
            assertEquals(1, firstBody["events"]?.jsonArray?.size)
            assertEquals(true, firstBody["hasMore"]?.jsonPrimitive?.content?.toBooleanStrict())
            assertEquals(HttpStatusCode.OK, clamped.status)
            val clampedBody = Json.parseToJsonElement(clamped.bodyAsText()).jsonObject
            assertEquals(false, clampedBody["hasMore"]?.jsonPrimitive?.content?.toBooleanStrict())
            assertEquals(
                listOf(
                    FakeSyncService.ChangesSinceCall(userId = 7, cursor = 0, limit = 1),
                    FakeSyncService.ChangesSinceCall(userId = 8, cursor = 0, limit = 500),
                ),
                service.changesSinceCalls,
            )
        }

    @Test
    fun `live sync streams events and a reconnect hint for a short-lived access token`() =
        testApplication {
            configureTestEnvironment()
            val eventHub =
                object : SyncEventHub {
                    override fun publish(
                        userId: Long,
                        eventId: Long,
                        originDeviceId: String?,
                    ) = Unit

                    override fun subscribe(userId: Long): Flow<SyncHint> =
                        flowOf(SyncHint(eventId = 57, originDeviceId = "another-device"))
                }
            application { installSyncRoutesTestApp(FakeSyncService(), eventHub) }
            val token =
                JwtTokenManager(
                    secret = TEST_JWT_SECRET,
                    audience = TEST_JWT_AUDIENCE,
                    issuer = TEST_JWT_ISSUER,
                    accessTokenExpiration = 10.seconds,
                ).generateAccessToken(
                    userId = 7,
                    role = "BUYER",
                    familyId = "sync-test-family",
                    issuedAt = Instant.now(),
                )

            val response =
                client.get("/api/v1/sync/live") {
                    bearerAuth(token)
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(listOf("no"), response.headers.getAll("X-Accel-Buffering"))
            assertEquals(
                listOf(SSE_VALUE_CACHE_CONTROL),
                response.headers.getAll("Cache-Control"),
            )
            val body = response.bodyAsText()
            assertTrue(body.contains("changed"))
            assertTrue(body.contains("57"))
            assertTrue(Regex("(?m)^id: ?57$").containsMatchIn(body))
            assertTrue(Regex("(?m)^retry: ?\\d+$").containsMatchIn(body))
            assertTrue(body.contains("reconnect"))
        }

    @Test
    fun `live sync suppresses own-device hints but forwards other and unknown origins`() =
        testApplication {
            configureTestEnvironment()
            val eventHub =
                object : SyncEventHub {
                    override fun publish(
                        userId: Long,
                        eventId: Long,
                        originDeviceId: String?,
                    ) = Unit

                    override fun subscribe(userId: Long): Flow<SyncHint> =
                        flow {
                            emit(SyncHint(eventId = 56, originDeviceId = "device-A"))
                            emit(SyncHint(eventId = 57, originDeviceId = "another-device"))
                            // Pace distinct non-self origins so Channel.CONFLATED flushes 57 before 58 arrives.
                            delay(50)
                            emit(SyncHint(eventId = 58, originDeviceId = null))
                        }
                }
            application { installSyncRoutesTestApp(FakeSyncService(), eventHub) }
            val token =
                JwtTokenManager(
                    secret = TEST_JWT_SECRET,
                    audience = TEST_JWT_AUDIENCE,
                    issuer = TEST_JWT_ISSUER,
                    accessTokenExpiration = 10.seconds,
                ).generateAccessToken(
                    userId = 7,
                    role = "BUYER",
                    familyId = "sync-test-family",
                    issuedAt = Instant.now(),
                )

            val response =
                client.get("/api/v1/sync/live") {
                    bearerAuth(token)
                    header(DEVICE_ID_HEADER, " device-A ")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = response.bodyAsText()
            assertFalse(body.contains("data: 56"))
            assertTrue(body.contains("data: 57"))
            assertTrue(body.contains("data: 58"))
        }

    @Test
    fun `live sync emits immediate changed event on connect when Last-Event-ID is behind`() =
        testApplication {
            configureTestEnvironment()
            val syncService = FakeSyncService()
            runBlocking {
                syncService.recordChange(7, SyncEntityType.VEHICLE, 1, SyncOperation.UPSERT)
                syncService.recordChange(7, SyncEntityType.VEHICLE, 2, SyncOperation.UPSERT)
            }
            val emptyHub =
                object : SyncEventHub {
                    override fun publish(
                        userId: Long,
                        eventId: Long,
                        originDeviceId: String?,
                    ) = Unit

                    override fun subscribe(userId: Long): Flow<SyncHint> = kotlinx.coroutines.flow.emptyFlow()
                }
            application { installSyncRoutesTestApp(syncService, emptyHub) }
            val token =
                JwtTokenManager(
                    secret = TEST_JWT_SECRET,
                    audience = TEST_JWT_AUDIENCE,
                    issuer = TEST_JWT_ISSUER,
                    accessTokenExpiration = 10.seconds,
                ).generateAccessToken(
                    userId = 7,
                    role = "BUYER",
                    familyId = "sync-test-family",
                    issuedAt = Instant.now(),
                )

            val response =
                client.get("/api/v1/sync/live") {
                    bearerAuth(token)
                    header("Last-Event-ID", "1")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = response.bodyAsText()
            assertTrue(body.contains("event: changed"))
            assertTrue(body.contains("data: 2"))
            assertTrue(Regex("(?m)^id: ?2$").containsMatchIn(body))
        }

    @Test
    fun `live sync ignores invalid or up-to-date Last-Event-ID headers`() =
        testApplication {
            configureTestEnvironment()
            val syncService = FakeSyncService()
            runBlocking {
                syncService.recordChange(7, SyncEntityType.VEHICLE, 1, SyncOperation.UPSERT)
            }
            val emptyHub =
                object : SyncEventHub {
                    override fun publish(
                        userId: Long,
                        eventId: Long,
                        originDeviceId: String?,
                    ) = Unit

                    override fun subscribe(userId: Long): Flow<SyncHint> = kotlinx.coroutines.flow.emptyFlow()
                }
            application { installSyncRoutesTestApp(syncService, emptyHub) }
            val token =
                JwtTokenManager(
                    secret = TEST_JWT_SECRET,
                    audience = TEST_JWT_AUDIENCE,
                    issuer = TEST_JWT_ISSUER,
                    accessTokenExpiration = 1.seconds,
                ).generateAccessToken(
                    userId = 7,
                    role = "BUYER",
                    familyId = "sync-test-family",
                    issuedAt = Instant.now(),
                )

            listOf("1", "-5", "not-a-number").forEach { headerValue ->
                val response =
                    client.get("/api/v1/sync/live") {
                        bearerAuth(token)
                        header("Last-Event-ID", headerValue)
                    }
                assertEquals(HttpStatusCode.OK, response.status)
                assertFalse(response.bodyAsText().contains("event: changed"))
            }
        }

    @Test
    fun `live sync rejects unknown role with 403 FORBIDDEN even when SSE limit is exhausted`() =
        testApplication {
            configureTestEnvironment()
            val sessionValidator = testAccessTokenSessionValidator()
            application {
                installTestModules(accessTokenSessionValidator = sessionValidator)
                routing {
                    apiV1 {
                        syncRoutes(
                            syncService = FakeSyncService(),
                            syncEventHub = InMemorySyncEventHub(),
                            accessTokenSessionValidator = sessionValidator,
                            pubNubSyncService = DisabledPubNubSyncService(),
                            isUserEmailVerified = { true },
                            sseLimiter = SseConnectionLimiter(maxPerUser = 0),
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1$SYNC_LIVE_PATH") {
                    bearerAuth(testAccessTokenFor(userId = 7, role = "UNKNOWN_ROLE"))
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("FORBIDDEN", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
        }

    @Test
    fun `unverified buyer and vendor receive 403 EMAIL_NOT_VERIFIED on sync endpoints`() =
        testApplication {
            configureTestEnvironment()
            application {
                installSyncRoutesTestApp(
                    syncService = FakeSyncService(),
                    isUserEmailVerified = { false },
                )
            }

            listOf("BUYER", "VENDOR").forEach { role ->
                val token = testAccessTokenFor(userId = 7, role = role)
                listOf("/api/v1/sync", "/api/v1$PUBNUB_SYNC_ACCESS_PATH", "/api/v1$SYNC_LIVE_PATH").forEach { path ->
                    val response = client.get(path) { bearerAuth(token) }
                    assertEquals(HttpStatusCode.Forbidden, response.status)
                    assertEquals(
                        "EMAIL_NOT_VERIFIED",
                        Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code,
                    )
                }
            }
        }
}
