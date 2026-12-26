/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.routing

import com.mozgobolt.core.TEST_JWT_AUDIENCE
import com.mozgobolt.core.TEST_JWT_ISSUER
import com.mozgobolt.core.TEST_JWT_SECRET
import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.data.idempotency.IDEMPOTENCY_KEY_HEADER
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
import com.mozgobolt.feature.user.routing.postJson
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingService
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryDispatchPlan
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryError
import com.mozgobolt.feature.vehicleTracking.domain.model.TelemetryPoint
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLiveEvent
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.domain.snapToCellCenter
import com.mozgobolt.feature.vehicleTracking.routing.dto.response.VehicleLocationBatchResponseDto
import com.mozgobolt.feature.vehicleTracking.service.H3CellIndexer
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class VehicleTrackingRoutesTest {
    private class FakeVehicleTrackingService : VehicleTrackingService {
        var result: AppResult<Unit, TelemetryError> = AppResult.Success(Unit)
        var callCount = 0
            private set
        var publishCount = 0
            private set
        var lastCall: Pair<Long, List<TelemetryPoint>>? = null
            private set
        var lastSessionFamilyId: String? = null
            private set

        override suspend fun prepareTelemetry(
            vendorUserId: Long,
            sessionFamilyId: String,
            points: List<TelemetryPoint>,
        ): AppResult<TelemetryDispatchPlan, TelemetryError> {
            callCount++
            lastCall = vendorUserId to points
            lastSessionFamilyId = sessionFamilyId
            return result.fold(
                onSuccess = {
                    AppResult.Success(
                        TelemetryDispatchPlan(
                            vehicleId = 12,
                            assignmentId = 34,
                            companyId = null,
                            sharesLocationWithCustomers = false,
                            updates = emptyList(),
                        ),
                    )
                },
                onError = { AppResult.Error(it) },
            )
        }

        override suspend fun publishTelemetry(plan: TelemetryDispatchPlan) {
            publishCount++
        }
    }

    @Test
    fun `telemetry route parses timestamps maps service outcomes and enforces vendor access`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleTrackingService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            service,
                            NoOpVehicleLocationHub(),
                            testAccessTokenSessionValidator(),
                            FakeIdempotencyStore(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val recordedAt = Instant.now().minusSeconds(30)
            val body =
                """{"points":[{"latitude":47.4979,"longitude":19.0402,"recordedAt":"$recordedAt"}]}"""

            val accepted =
                postJson("/api/v1/vehicle-tracking/telemetry", body) {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.Accepted, accepted.status)
            assertEquals(42L to listOf(TelemetryPoint(47.4979, 19.0402, recordedAt)), service.lastCall)
            assertEquals("test-family", service.lastSessionFamilyId)

            service.result = AppResult.Error(TelemetryError.NOT_LINKED_TO_VEHICLE)
            val unlinked =
                postJson("/api/v1/vehicle-tracking/telemetry", body) {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }
            assertEquals(HttpStatusCode.Conflict, unlinked.status)

            val buyer =
                postJson("/api/v1/vehicle-tracking/telemetry", body) {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "BUYER"))
                }
            val unauthenticated = postJson("/api/v1/vehicle-tracking/telemetry", body)

            assertEquals(HttpStatusCode.Forbidden, buyer.status)
            assertEquals(HttpStatusCode.Unauthorized, unauthenticated.status)
            assertEquals(2, service.callCount, "rejected requests must not reach the service")
        }

    @Test
    fun `telemetry retry with the same idempotency key publishes the batch only once`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleTrackingService()
            val idempotencyStore = FakeIdempotencyStore()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            service,
                            NoOpVehicleLocationHub(),
                            testAccessTokenSessionValidator(),
                            idempotencyStore,
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")
            val recordedAt = Instant.now().minusSeconds(30)
            val body =
                """{"points":[{"latitude":47.4979,"longitude":19.0402,"recordedAt":"$recordedAt"}]}"""

            val first =
                postJson("/api/v1/vehicle-tracking/telemetry", body) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, "telemetry-batch-1")
                }
            val replay =
                postJson("/api/v1/vehicle-tracking/telemetry", body) {
                    bearerAuth(token)
                    header(IDEMPOTENCY_KEY_HEADER, "telemetry-batch-1")
                }

            assertEquals(HttpStatusCode.Accepted, first.status)
            assertEquals(HttpStatusCode.Accepted, replay.status)
            assertEquals("true", replay.headers["X-Idempotency-Replayed"])
            assertEquals(1, service.callCount)
            assertEquals(1, service.publishCount)
        }

    @Test
    fun `live route accepts nearby and rejects the nationwide feed`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            FakeVehicleTrackingService(),
                            NoOpVehicleLocationHub(),
                            testAccessTokenSessionValidator(),
                            FakeIdempotencyStore(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token =
                JwtTokenManager(
                    secret = TEST_JWT_SECRET,
                    audience = TEST_JWT_AUDIENCE,
                    issuer = TEST_JWT_ISSUER,
                    accessTokenExpiration = 30.seconds,
                ).generateAccessToken(
                    userId = 42,
                    role = "BUYER",
                    familyId = "tracking-test-family",
                    issuedAt = Instant.now(),
                )

            val nationwide =
                client.get("/api/v1/vehicle-tracking/live?scope=all") {
                    bearerAuth(token)
                }
            val nearby =
                client.get("/api/v1/vehicle-tracking/live?scope=nearby&lat=47.4979&lon=19.0402") {
                    bearerAuth(token)
                }

            assertEquals(HttpStatusCode.BadRequest, nationwide.status)
            assertInvalidLiveQuery(nationwide.bodyAsText())
            assertEquals(HttpStatusCode.OK, nearby.status)
            val expectedArea = H3CellIndexer().snapToCellCenter(47.4979, 19.0402)
            assertTrue(
                nearby.bodyAsText().contains(
                    """"area":{"latitude":${expectedArea.latitude},"longitude":${expectedArea.longitude},""" +
                        """"radiusKm":5.0}""",
                ),
            )
        }

    @Test
    fun `live route signals reconnect and closes when a slow feed requires a fresh snapshot`() =
        testApplication {
            configureTestEnvironment()
            val resyncHub =
                object : VehicleLocationHub {
                    override fun publish(update: VehicleLocationUpdate) = Unit

                    override fun markOffline(vehicleId: Long) = Unit

                    override fun lastKnownLocation(vehicleId: Long): VehicleLocationUpdate? = null

                    override fun subscribeNear(
                        latitude: Double,
                        longitude: Double,
                        radiusKm: Double,
                    ): Flow<VehicleLiveEvent> =
                        flow {
                            emit(VehicleLiveEvent.ResyncRequired)
                            awaitCancellation()
                        }

                    override fun snapshotNear(
                        latitude: Double,
                        longitude: Double,
                        radiusKm: Double,
                    ): List<VehicleLocationUpdate> = emptyList()
                }
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            FakeVehicleTrackingService(),
                            resyncHub,
                            testAccessTokenSessionValidator(),
                            FakeIdempotencyStore(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/vehicle-tracking/live?scope=nearby&lat=47.4979&lon=19.0402") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "BUYER"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(listOf("no"), response.headers.getAll("X-Accel-Buffering"))
            assertEquals(
                listOf(SSE_VALUE_CACHE_CONTROL),
                response.headers.getAll("Cache-Control"),
            )
            val body = response.bodyAsText()
            assertTrue(body.contains("reconnect"))
            assertTrue(Regex("(?m)^retry: ?\\d+$").containsMatchIn(body))
        }

    @Test
    fun `live route is buyer-only`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            FakeVehicleTrackingService(),
                            NoOpVehicleLocationHub(),
                            testAccessTokenSessionValidator(),
                            FakeIdempotencyStore(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/vehicle-tracking/live?scope=nearby&lat=47.4979&lon=19.0402") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("FORBIDDEN", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
        }

    @Test
    fun `live route rejects VENDOR with 403 FORBIDDEN before email verification or SSE limit`() =
        testApplication {
            configureTestEnvironment()
            var emailCheckCalls = 0
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            FakeVehicleTrackingService(),
                            NoOpVehicleLocationHub(),
                            testAccessTokenSessionValidator(),
                            FakeIdempotencyStore(),
                            sseLimiter = SseConnectionLimiter(maxPerUser = 0),
                            isUserEmailVerified = {
                                emailCheckCalls++
                                false
                            },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/vehicle-tracking/live?scope=nearby&lat=47.4979&lon=19.0402") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("FORBIDDEN", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, emailCheckCalls)
        }

    @Test
    fun `unverified buyer receives 403 EMAIL_NOT_VERIFIED on live route`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            FakeVehicleTrackingService(),
                            NoOpVehicleLocationHub(),
                            testAccessTokenSessionValidator(),
                            FakeIdempotencyStore(),
                            isUserEmailVerified = { false },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/vehicle-tracking/live?scope=nearby&lat=47.4979&lon=19.0402") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "BUYER"))
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("EMAIL_NOT_VERIFIED", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
        }

    @Test
    fun `unverified buyer receives 403 EMAIL_NOT_VERIFIED even when SSE limit is exhausted`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            FakeVehicleTrackingService(),
                            NoOpVehicleLocationHub(),
                            testAccessTokenSessionValidator(),
                            FakeIdempotencyStore(),
                            sseLimiter = SseConnectionLimiter(maxPerUser = 0),
                            isUserEmailVerified = { false },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/vehicle-tracking/live?scope=nearby&lat=47.4979&lon=19.0402") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "BUYER"))
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("EMAIL_NOT_VERIFIED", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
        }

    @Test
    fun `exceeding SSE connection cap returns 429 TOO_MANY_SSE_CONNECTIONS`() =
        testApplication {
            configureTestEnvironment()
            val exhaustedLimiter = SseConnectionLimiter(maxPerUser = 1).apply { tryAcquire(userId = 42) }
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            FakeVehicleTrackingService(),
                            NoOpVehicleLocationHub(),
                            testAccessTokenSessionValidator(),
                            FakeIdempotencyStore(),
                            isUserEmailVerified = { true },
                            sseLimiter = exhaustedLimiter,
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/vehicle-tracking/live?scope=nearby&lat=47.4979&lon=19.0402") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "BUYER"))
                }

            assertEquals(HttpStatusCode.TooManyRequests, response.status)
            assertTrue(response.bodyAsText().contains("TOO_MANY_SSE_CONNECTIONS"))
        }

    @Test
    fun `invalid live request returns a problem before opening the stream`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            FakeVehicleTrackingService(),
                            NoOpVehicleLocationHub(),
                            testAccessTokenSessionValidator(),
                            FakeIdempotencyStore(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/vehicle-tracking/live?lat=47.4979&lon=19.0402&radiusKm=not-a-number") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "BUYER"))
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertInvalidLiveQuery(response.bodyAsText())
        }

    @Test
    fun `live route rejects conflicting radius parameters before opening a stream`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            FakeVehicleTrackingService(),
                            NoOpVehicleLocationHub(),
                            testAccessTokenSessionValidator(),
                            FakeIdempotencyStore(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/vehicle-tracking/live?lat=47.5&lon=19.0&radiusKm=5&radiusKm=25") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "BUYER"))
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertInvalidLiveQuery(response.bodyAsText())
        }

    private fun assertInvalidLiveQuery(body: String) {
        val problem = Json.decodeFromString<ProblemDetails>(body)
        assertEquals("urn:mozgobolt:problem:invalid-request", problem.type)
        assertEquals("Bad Request", problem.title)
        assertEquals(HttpStatusCode.BadRequest.value, problem.status)
        assertEquals("INVALID_REQUEST", problem.code)
        assertEquals("/api/v1/vehicle-tracking/live", problem.instance)
        assertNotNull(problem.detail)
    }

    @Test
    fun `an inactive session at stream delivery receives no location snapshot`() =
        testApplication {
            configureTestEnvironment()
            val update =
                VehicleLocationUpdate(
                    vehicleId = 12,
                    vendorUserId = 42,
                    latitude = 47.5,
                    longitude = 19.0,
                    recordedAt = Instant.now(),
                    cellId = CellId("opaque-cell"),
                    assignmentId = 99,
                    sharesLocationWithCustomers = true,
                )
            val validator =
                object : AccessTokenSessionValidator {
                    override suspend fun remainingValidity(
                        userId: Long,
                        familyId: String,
                        expiresAt: Instant,
                    ) = 10.seconds

                    override suspend fun isActive(
                        userId: Long,
                        familyId: String,
                        expiresAt: Instant,
                    ) = false
                }
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            FakeVehicleTrackingService(),
                            LocationEventHub(update),
                            validator,
                            FakeIdempotencyStore(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/vehicle-tracking/live?lat=47.5&lon=19.0") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "BUYER"))
                }

            assertFalse(response.bodyAsText().contains("event: snapshot"))
        }

    @Test
    fun `live route emits one snapshot and update batches`() =
        testApplication {
            configureTestEnvironment()
            val aliasCodec = LiveVehicleAliasCodec(UUID.randomUUID().toString())
            val recordedAt = Instant.now().minusSeconds(10)
            val update =
                VehicleLocationUpdate(
                    vehicleId = 12,
                    vendorUserId = 42,
                    latitude = 47.5,
                    longitude = 19.0,
                    recordedAt = recordedAt,
                    cellId = CellId("opaque-cell"),
                    assignmentId = 99,
                    sharesLocationWithCustomers = true,
                )
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            FakeVehicleTrackingService(),
                            LocationEventHub(update),
                            testAccessTokenSessionValidator(),
                            FakeIdempotencyStore(),
                            isUserEmailVerified = { true },
                            liveVehicleAliasCodec = aliasCodec,
                        )
                    }
                }
            }
            val token =
                JwtTokenManager(
                    secret = TEST_JWT_SECRET,
                    audience = TEST_JWT_AUDIENCE,
                    issuer = TEST_JWT_ISSUER,
                    accessTokenExpiration = 10.seconds,
                ).generateAccessToken(
                    userId = 42,
                    role = "BUYER",
                    familyId = "tracking-test-family",
                    issuedAt = Instant.now(),
                )

            val response =
                client.get("/api/v1/vehicle-tracking/live?scope=nearby&lat=47.5&lon=19.0") {
                    bearerAuth(token)
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val events = response.bodyAsText()
            val expectedAlias = aliasCodec.encode(vehicleId = 12, assignmentId = 99, asOf = Instant.now())
            assertEquals("event: snapshot", events.lineSequence().first { it.startsWith("event:") })
            assertEquals(1, events.lineSequence().count { it == "event: snapshot" })
            assertEquals(2, events.lineSequence().count { it == "event: updates" })
            assertTrue(events.contains(""""vehicleAlias":"$expectedAlias""""))
            assertTrue(events.contains(""""offlineVehicleAliases":["$expectedAlias"]"""))
            assertFalse(events.contains("vehicleId"))
            assertFalse(events.contains("assignmentId"))
        }

    @Test
    fun `a position that expires before SSE delivery is removed instead of arriving as a live pin`() =
        testApplication {
            configureTestEnvironment()
            val aliasCodec = LiveVehicleAliasCodec(UUID.randomUUID().toString())
            val expired =
                VehicleLocationUpdate(
                    vehicleId = 12,
                    vendorUserId = 42,
                    latitude = 47.5,
                    longitude = 19.0,
                    recordedAt = Instant.now().minusSeconds(301),
                    receivedAt = Instant.now(),
                    cellId = CellId("opaque-cell"),
                    assignmentId = 99,
                    sharesLocationWithCustomers = true,
                )
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            FakeVehicleTrackingService(),
                            LocationEventHub(expired),
                            testAccessTokenSessionValidator(),
                            FakeIdempotencyStore(),
                            isUserEmailVerified = { true },
                            liveVehicleAliasCodec = aliasCodec,
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/vehicle-tracking/live?lat=47.5&lon=19.0") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "BUYER"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val (snapshot, firstUpdate) =
                response
                    .bodyAsText()
                    .lineSequence()
                    .filter { it.startsWith("data:") }
                    .take(2)
                    .map { Json.decodeFromString<VehicleLocationBatchResponseDto>(it.removePrefix("data:").trim()) }
                    .toList()
            val expectedExpiredAlias = aliasCodec.encode(vehicleId = 12, assignmentId = 99, asOf = Instant.now())
            assertEquals(emptyList(), snapshot.positions)
            assertEquals(
                VehicleLocationBatchResponseDto(
                    positions = emptyList(),
                    offlineVehicleAliases = listOf(expectedExpiredAlias),
                ),
                firstUpdate,
            )
        }

    private class LocationEventHub(
        private val update: VehicleLocationUpdate,
    ) : VehicleLocationHub {
        override fun publish(update: VehicleLocationUpdate) = Unit

        override fun markOffline(vehicleId: Long) = Unit

        override fun lastKnownLocation(vehicleId: Long): VehicleLocationUpdate? =
            update.takeIf {
                it.vehicleId ==
                    vehicleId
            }

        override fun subscribeNear(
            latitude: Double,
            longitude: Double,
            radiusKm: Double,
        ): Flow<VehicleLiveEvent> =
            flowOf(VehicleLiveEvent.Position(update), VehicleLiveEvent.Offline(update.vehicleId))

        override fun snapshotNear(
            latitude: Double,
            longitude: Double,
            radiusKm: Double,
        ): List<VehicleLocationUpdate> = listOf(update)
    }

    @Test
    fun `unverified vendor receives 403 EMAIL_NOT_VERIFIED on telemetry ingestion`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeVehicleTrackingService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        vehicleTrackingRoutes(
                            service,
                            NoOpVehicleLocationHub(),
                            testAccessTokenSessionValidator(),
                            FakeIdempotencyStore(),
                            isUserEmailVerified = { false },
                        )
                    }
                }
            }
            val recordedAt = Instant.now().minusSeconds(30)
            val body =
                """{"points":[{"latitude":47.4979,"longitude":19.0402,"recordedAt":"$recordedAt"}]}"""

            val response =
                postJson("/api/v1/vehicle-tracking/telemetry", body) {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("EMAIL_NOT_VERIFIED", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, service.callCount)
        }
}
