/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehiclePing.routing

import com.mozgobolt.core.TEST_JWT_AUDIENCE
import com.mozgobolt.core.TEST_JWT_ISSUER
import com.mozgobolt.core.TEST_JWT_SECRET
import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.data.idempotency.IDEMPOTENCY_KEY_HEADER
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.modules.plugin.SSE_VALUE_CACHE_CONTROL
import com.mozgobolt.core.modules.plugin.SseConnectionLimiter
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.feature.user.routing.postJson
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingHub
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingService
import com.mozgobolt.feature.vehiclePing.domain.model.PingError
import com.mozgobolt.feature.vehiclePing.domain.model.VehiclePing
import com.mozgobolt.feature.vehiclePing.domain.model.VehiclePingNotification
import com.mozgobolt.feature.vehiclePing.domain.model.VehiclePingOutcome
import com.mozgobolt.feature.vehiclePing.service.InMemoryVehiclePingHub
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val VALID_PING_BODY = """{"latitude":47.4979,"longitude":19.0402}"""

class VehiclePingRoutesTest {
    private class FakeVehiclePingService : VehiclePingService {
        var pingCallCount = 0
            private set
        var dispatchPingCallCount = 0
            private set
        var pingResult: AppResult<VehiclePingOutcome, PingError> =
            AppResult.Success(
                VehiclePingOutcome(
                    ping = VehiclePing(vehicleId = 10, buyerUserId = 1, sentAt = Instant.now()),
                    vendorUserId = 500,
                    notification =
                        VehiclePingNotification(
                            vehicleId = 10,
                            sentAt = Instant.now(),
                            latitude = 47.5,
                            longitude = 19.0,
                        ),
                ),
            )

        override suspend fun ping(
            buyerUserId: Long,
            vehicleId: Long,
            latitude: Double,
            longitude: Double,
        ): AppResult<VehiclePingOutcome, PingError> {
            pingCallCount++
            return pingResult
        }

        override suspend fun dispatchPing(outcome: VehiclePingOutcome) {
            dispatchPingCallCount++
        }
    }

    private fun Application.installApp(
        service: VehiclePingService = FakeVehiclePingService(),
        hub: VehiclePingHub = InMemoryVehiclePingHub(),
        idempotencyStore: FakeIdempotencyStore = FakeIdempotencyStore(),
        sseLimiter: SseConnectionLimiter = SseConnectionLimiter(),
        isUserEmailVerified: suspend (Long) -> Boolean = { true },
    ) {
        installTestModules()
        routing {
            apiV1 {
                vehiclePingRoutes(
                    service,
                    hub,
                    idempotencyStore,
                    com.mozgobolt.core.testAccessTokenSessionValidator(),
                    isUserEmailVerified = isUserEmailVerified,
                    sseLimiter = sseLimiter,
                )
            }
        }
    }

    @Test
    fun `a buyer pinging a vehicle gets accepted`() =
        testApplication {
            configureTestEnvironment()
            application { installApp() }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response =
                postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                }

            assertEquals(HttpStatusCode.Accepted, response.status)
            assertEquals("", response.bodyAsText())
            assertFalse(response.headers[HttpHeaders.ContentType]?.contains("application/json") == true)
        }

    @Test
    fun `pinging a vehicle without an idempotency key returns 400 MISSING_IDEMPOTENCY_KEY`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            application { installApp(service) }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response = postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) { bearerAuth(token) }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("MISSING_IDEMPOTENCY_KEY", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, service.pingCallCount)
        }

    @Test
    fun `pinging a vehicle with a blank idempotency key returns 400 INVALID_IDEMPOTENCY_KEY`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            application { installApp(service) }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response =
                postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, "   ")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("INVALID_IDEMPOTENCY_KEY", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, service.pingCallCount)
        }

    @Test
    fun `unverified buyer pinging a vehicle gets 403 EMAIL_NOT_VERIFIED before validation or service call`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            application {
                installApp(service = service, isUserEmailVerified = { false })
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")
            val invalidBody = """{"latitude":999.0,"longitude":19.0402}"""

            val response =
                postJson("/api/v1/vehicles/10/ping", invalidBody) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, "unverified-buyer-ping-key")
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("EMAIL_NOT_VERIFIED", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, service.pingCallCount)
        }

    @Test
    fun `verified buyer succeeds on ping after unverified 403 did not store an idempotent response`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            val idempotencyStore = FakeIdempotencyStore()
            var isVerified = false
            application {
                installApp(
                    service = service,
                    idempotencyStore = idempotencyStore,
                    isUserEmailVerified = { isVerified },
                )
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val unverifiedResponse =
                postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, "verify-then-ping-key")
                }
            assertEquals(HttpStatusCode.Forbidden, unverifiedResponse.status)
            assertEquals(
                "EMAIL_NOT_VERIFIED",
                Json.decodeFromString<ProblemDetails>(unverifiedResponse.bodyAsText()).code,
            )
            assertEquals(0, service.pingCallCount)

            isVerified = true
            val verifiedResponse =
                postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, "verify-then-ping-key")
                }
            assertEquals(HttpStatusCode.Accepted, verifiedResponse.status)
            assertEquals(null, verifiedResponse.headers["X-Idempotency-Replayed"])
            assertEquals(1, service.pingCallCount)
        }

    @Test
    fun `retrying a ping with the same idempotency key replays the accepted response`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            val idempotencyStore = FakeIdempotencyStore()
            application { installApp(service, idempotencyStore = idempotencyStore) }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val first =
                postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, "ping-retry-key")
                }
            val replay =
                postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, "ping-retry-key")
                }

            assertEquals(HttpStatusCode.Accepted, first.status)
            assertEquals(HttpStatusCode.Accepted, replay.status)
            assertEquals("true", replay.headers["X-Idempotency-Replayed"])
            assertEquals("", replay.bodyAsText())
            assertFalse(replay.headers[HttpHeaders.ContentType]?.contains("application/json") == true)
            assertEquals(1, service.pingCallCount)
            assertEquals(1, service.dispatchPingCallCount, "a replay must not dispatch the ping twice")
        }

    @Test
    fun `an idempotency key cannot be reused for a different vehicle`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            val idempotencyStore = FakeIdempotencyStore()
            application { installApp(service, idempotencyStore = idempotencyStore) }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val first =
                postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, "ping-conflict-key")
                }
            val conflicting =
                postJson("/api/v1/vehicles/11/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, "ping-conflict-key")
                }

            assertEquals(HttpStatusCode.Accepted, first.status)
            assertEquals(HttpStatusCode.UnprocessableEntity, conflicting.status)
            assertEquals(1, service.pingCallCount)
        }

    @Test
    fun `an idempotency key used by another buyer is isolated and does not replay the first buyer's ping`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            val idempotencyStore = FakeIdempotencyStore()
            application { installApp(service, idempotencyStore = idempotencyStore) }

            val first =
                postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) {
                    bearerAuth(testAccessTokenFor(userId = 1, role = "BUYER"))
                    header(IDEMPOTENCY_KEY_HEADER, "ping-user-scope-key")
                }
            val secondBuyer =
                postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) {
                    bearerAuth(testAccessTokenFor(userId = 2, role = "BUYER"))
                    header(IDEMPOTENCY_KEY_HEADER, "ping-user-scope-key")
                }

            assertEquals(HttpStatusCode.Accepted, first.status)
            assertEquals(HttpStatusCode.Accepted, secondBuyer.status)
            assertNull(secondBuyer.headers["X-Idempotency-Replayed"])
            assertEquals(2, service.pingCallCount)
        }

    @Test
    fun `a vendor pinging a vehicle is forbidden — only buyers may ping`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            var emailCheckCalls = 0
            application {
                installApp(
                    service = service,
                    isUserEmailVerified = {
                        emailCheckCalls++
                        false
                    },
                )
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            val response = postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) { bearerAuth(token) }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("FORBIDDEN", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, emailCheckCalls)
            assertEquals(0, service.pingCallCount, "the service must never be reached for the wrong role")
        }

    @Test
    fun `pinging without a token is unauthorized`() =
        testApplication {
            configureTestEnvironment()
            application { installApp() }

            val response = postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) {}

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    @Test
    fun `an invalid vehicle id in the path is rejected before the service is called`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            application { installApp(service) }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response =
                postJson("/api/v1/vehicles/not-a-number/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(0, service.pingCallCount)
        }

    @Test
    fun `an overflowing vehicle id in the path is rejected before the service is called`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            application { installApp(service) }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response =
                postJson("/api/v1/vehicles/999999999999999999999/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(0, service.pingCallCount)
        }

    @Test
    fun `an out-of-range latitude is rejected before reaching the service`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            application { installApp(service) }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")
            val body = """{"latitude":190.0,"longitude":19.0402}"""

            val response =
                postJson("/api/v1/vehicles/10/ping", body) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(0, service.pingCallCount)
        }

    @Test
    fun `an out-of-range longitude is rejected before reaching the service`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            application { installApp(service) }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")
            val body = """{"latitude":47.4979,"longitude":-190.0}"""

            val response =
                postJson("/api/v1/vehicles/10/ping", body) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(0, service.pingCallCount)
        }

    @Test
    fun `a vehicle with no active assignment maps to conflict`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            service.pingResult = AppResult.Error(PingError.VEHICLE_NOT_ACTIVE)
            application { installApp(service) }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response =
                postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                }

            assertEquals(HttpStatusCode.Conflict, response.status)
        }

    @Test
    fun `a cooldown-active rejection maps to too many requests`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            service.pingResult = AppResult.Error(PingError.COOLDOWN_ACTIVE)
            application { installApp(service) }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response =
                postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                }

            assertEquals(HttpStatusCode.TooManyRequests, response.status)
        }

    @Test
    fun `retrying a cooldown rejection with the same key rechecks the service`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            val acceptedResult = service.pingResult
            service.pingResult = AppResult.Error(PingError.COOLDOWN_ACTIVE)
            val idempotencyStore = FakeIdempotencyStore()
            application { installApp(service, idempotencyStore = idempotencyStore) }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val first =
                postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, "ping-cooldown-retry-key")
                }
            service.pingResult = acceptedResult
            val retry =
                postJson("/api/v1/vehicles/10/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, "ping-cooldown-retry-key")
                }

            assertEquals(HttpStatusCode.TooManyRequests, first.status)
            assertEquals(HttpStatusCode.Accepted, retry.status)
            assertEquals(2, service.pingCallCount)
            assertEquals(1, service.dispatchPingCallCount)
        }

    @Test
    fun `pinging an unknown vehicle maps to not found`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehiclePingService()
            service.pingResult = AppResult.Error(PingError.VEHICLE_NOT_FOUND)
            application { installApp(service) }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response =
                postJson("/api/v1/vehicles/999/ping", VALID_PING_BODY) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                }

            assertEquals(HttpStatusCode.NotFound, response.status)
        }

    @Test
    fun `vendor live route streams ping notifications while buyers do not subscribe`() =
        testApplication {
            configureTestEnvironment()
            val subscribedUsers = mutableListOf<Long>()
            val hub =
                object : VehiclePingHub {
                    override fun publish(
                        vendorUserId: Long,
                        notification: VehiclePingNotification,
                    ) = Unit

                    override fun subscribe(vendorUserId: Long): Flow<VehiclePingNotification> {
                        subscribedUsers += vendorUserId
                        return flowOf(
                            VehiclePingNotification(
                                vehicleId = 12,
                                sentAt = Instant.parse("2026-01-02T03:04:05Z"),
                                latitude = 47.5,
                                longitude = 19.0,
                            ),
                        )
                    }
                }
            application { installApp(hub = hub) }
            val tokenManager =
                JwtTokenManager(
                    secret = TEST_JWT_SECRET,
                    audience = TEST_JWT_AUDIENCE,
                    issuer = TEST_JWT_ISSUER,
                    accessTokenExpiration = 10.seconds,
                )

            val vendorResponse =
                client.get("/api/v1$VEHICLE_PING_LIVE_PATH") {
                    bearerAuth(
                        tokenManager.generateAccessToken(
                            userId = 42,
                            role = "VENDOR",
                            familyId = "vendor-test-family",
                            issuedAt = Instant.now(),
                        ),
                    )
                }
            val buyerResponse =
                client.get("/api/v1$VEHICLE_PING_LIVE_PATH") {
                    bearerAuth(
                        tokenManager.generateAccessToken(
                            userId = 43,
                            role = "BUYER",
                            familyId = "buyer-test-family",
                            issuedAt = Instant.now(),
                        ),
                    )
                }

            assertEquals(HttpStatusCode.OK, vendorResponse.status)
            assertEquals(listOf("no"), vendorResponse.headers.getAll("X-Accel-Buffering"))
            assertEquals(
                listOf(SSE_VALUE_CACHE_CONTROL),
                vendorResponse.headers.getAll("Cache-Control"),
            )
            val vendorEvents = vendorResponse.bodyAsText()
            assertTrue(vendorEvents.contains("ping"))
            assertTrue(vendorEvents.contains("\"vehicleId\":12"))
            assertTrue(Regex("(?m)^retry: ?\\d+$").containsMatchIn(vendorEvents))
            assertTrue(vendorEvents.contains("reconnect"))
            assertEquals(HttpStatusCode.Forbidden, buyerResponse.status)
            assertEquals(listOf(42L), subscribedUsers)
        }

    @Test
    fun `vendor live route rejects BUYER with 403 FORBIDDEN even when SSE limit is exhausted`() =
        testApplication {
            configureTestEnvironment()
            application {
                installApp(sseLimiter = SseConnectionLimiter(maxPerUser = 0))
            }

            val response =
                client.get("/api/v1$VEHICLE_PING_LIVE_PATH") {
                    bearerAuth(testAccessTokenFor(userId = 43, role = "BUYER"))
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("FORBIDDEN", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
        }

    @Test
    fun `unverified vendor receives 403 EMAIL_NOT_VERIFIED on ping live stream`() =
        testApplication {
            configureTestEnvironment()
            application {
                installApp(isUserEmailVerified = { false })
            }

            val response =
                client.get("/api/v1$VEHICLE_PING_LIVE_PATH") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("EMAIL_NOT_VERIFIED", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
        }
}
