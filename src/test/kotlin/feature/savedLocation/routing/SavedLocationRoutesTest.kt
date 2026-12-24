/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.savedLocation.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.pageResultFromOversized
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.routing.pagination.PaginatedResponseDto
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.testPaginationCursorCodec
import com.mozgobolt.feature.savedLocation.domain.SavedLocationService
import com.mozgobolt.feature.savedLocation.domain.model.SavedLocationError
import com.mozgobolt.feature.savedLocation.domain.model.UserSavedLocation
import com.mozgobolt.feature.savedLocation.routing.dto.response.SavedLocationResponseDto
import com.mozgobolt.feature.user.routing.postJson
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SavedLocationRoutesTest {
    private class FakeSavedLocationService : SavedLocationService {
        var createSavedLocationCallCount = 0
            private set
        var createSavedLocationResult: AppResult<UserSavedLocation, SavedLocationError> =
            AppResult.Success(
                UserSavedLocation(
                    id = 1,
                    userId = 1,
                    label = "Home",
                    latitude = 47.4979,
                    longitude = 19.0402,
                    radiusKm = 2.5,
                    createdAt = Instant.now(),
                ),
            )
        var listSavedLocationsCallCount = 0
            private set
        var listSavedLocationsResult: List<UserSavedLocation> = emptyList()
        var deleteSavedLocationResult: AppResult<Unit, SavedLocationError> = AppResult.Success(Unit)

        override suspend fun createSavedLocation(
            userId: Long,
            label: String,
            latitude: Double,
            longitude: Double,
            radiusKm: Double,
        ): AppResult<UserSavedLocation, SavedLocationError> {
            createSavedLocationCallCount++
            return createSavedLocationResult
        }

        override suspend fun listSavedLocations(
            userId: Long,
            maxPageSize: Int,
            cursor: IdKeysetCursor?,
        ): PageResult<UserSavedLocation> {
            listSavedLocationsCallCount++
            val matching =
                listSavedLocationsResult
                    .filter { cursor == null || it.id > cursor.id }
                    .sortedBy(UserSavedLocation::id)
                    .take(maxPageSize + 1)
            return pageResultFromOversized(matching, maxPageSize)
        }

        override suspend fun deleteSavedLocation(
            userId: Long,
            savedLocationId: Long,
        ): AppResult<Unit, SavedLocationError> = deleteSavedLocationResult
    }

    @Test
    fun `creating a saved location twice with the same idempotency key does not call the service twice`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSavedLocationService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        savedLocationRoutes(
                            service,
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")
            val body = """{"label":"Home","latitude":47.4979,"longitude":19.0402,"radiusKm":2.5}"""

            val first =
                postJson("/api/v1/saved-locations", body) {
                    bearerAuth(token)
                    header("Idempotency-Key", "saved-location-key-1")
                }
            val second =
                postJson("/api/v1/saved-locations", body) {
                    bearerAuth(token)
                    header("Idempotency-Key", "saved-location-key-1")
                }

            assertEquals(HttpStatusCode.Created, first.status)
            assertEquals("/api/v1/saved-locations/1", first.headers[HttpHeaders.Location])
            assertEquals(HttpStatusCode.Created, second.status)
            assertEquals("/api/v1/saved-locations/1", second.headers[HttpHeaders.Location])
            assertEquals("true", second.headers["X-Idempotency-Replayed"])
            assertEquals(1, service.createSavedLocationCallCount, "the handler must not run a second time on replay")
        }

    @Test
    fun `creating a saved location without an idempotency key returns 400 MISSING_IDEMPOTENCY_KEY`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSavedLocationService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        savedLocationRoutes(
                            service,
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")
            val body = """{"label":"Home","latitude":47.4979,"longitude":19.0402,"radiusKm":2.5}"""

            val response = postJson("/api/v1/saved-locations", body) { bearerAuth(token) }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("MISSING_IDEMPOTENCY_KEY", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, service.createSavedLocationCallCount)
        }

    @Test
    fun `creating a saved location with a blank idempotency key returns 400 INVALID_IDEMPOTENCY_KEY`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSavedLocationService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        savedLocationRoutes(
                            service,
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")
            val body = """{"label":"Home","latitude":47.4979,"longitude":19.0402,"radiusKm":2.5}"""

            val response =
                postJson("/api/v1/saved-locations", body) {
                    bearerAuth(token)
                    header("Idempotency-Key", "")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("INVALID_IDEMPOTENCY_KEY", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, service.createSavedLocationCallCount)
        }

    @Test
    fun `an out-of-range latitude is rejected before reaching the service`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSavedLocationService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        savedLocationRoutes(
                            service,
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")
            val body = """{"label":"Home","latitude":190.0,"longitude":19.0402,"radiusKm":2.5}"""

            val response =
                postJson("/api/v1/saved-locations", body) {
                    bearerAuth(token)
                    header("Idempotency-Key", UUID.randomUUID().toString())
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(0, service.createSavedLocationCallCount)
        }

    @Test
    fun `a radius over the max is rejected before reaching the service`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSavedLocationService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        savedLocationRoutes(
                            service,
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")
            val body = """{"label":"Home","latitude":47.4979,"longitude":19.0402,"radiusKm":500.0}"""

            val response =
                postJson("/api/v1/saved-locations", body) {
                    bearerAuth(token)
                    header("Idempotency-Key", UUID.randomUUID().toString())
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(0, service.createSavedLocationCallCount)
        }

    @Test
    fun `listing saved locations returns paginated data and empty data array when none exist`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSavedLocationService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        savedLocationRoutes(
                            service,
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val emptyResponse = client.get("/api/v1/saved-locations") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, emptyResponse.status)
            assertEquals(
                PaginatedResponseDto(data = emptyList<SavedLocationResponseDto>()),
                Json.decodeFromString<PaginatedResponseDto<SavedLocationResponseDto>>(emptyResponse.bodyAsText()),
            )
            assertFalse("nextPageToken" in Json.parseToJsonElement(emptyResponse.bodyAsText()).jsonObject)

            service.listSavedLocationsResult =
                listOf(
                    UserSavedLocation(10, 1, "Home", 47.4, 19.0, 2.0, Instant.now()),
                    UserSavedLocation(20, 1, "Work", 47.5, 19.1, 3.0, Instant.now()),
                    UserSavedLocation(30, 1, "Gym", 47.6, 19.2, 4.0, Instant.now()),
                )

            val page1 = client.get("/api/v1/saved-locations?maxPageSize=2") { bearerAuth(token) }
            assertEquals(HttpStatusCode.OK, page1.status)
            val dto1 = Json.decodeFromString<PaginatedResponseDto<SavedLocationResponseDto>>(page1.bodyAsText())
            assertEquals(listOf(10L, 20L), dto1.data.map { it.id })
            val nextToken = assertNotNull(dto1.nextPageToken)

            val page2 =
                client.get("/api/v1/saved-locations?maxPageSize=2&pageToken=$nextToken") {
                    bearerAuth(token)
                }
            assertEquals(HttpStatusCode.OK, page2.status)
            val dto2 = Json.decodeFromString<PaginatedResponseDto<SavedLocationResponseDto>>(page2.bodyAsText())
            assertEquals(listOf(30L), dto2.data.map { it.id })
            assertNull(dto2.nextPageToken)

            val duplicateParam =
                client.get("/api/v1/saved-locations?maxPageSize=2&maxPageSize=3") {
                    bearerAuth(token)
                }
            assertEquals(HttpStatusCode.BadRequest, duplicateParam.status)
            assertEquals(
                "INVALID_PAGINATION_PARAM",
                Json.decodeFromString<ProblemDetails>(duplicateParam.bodyAsText()).code,
            )
            assertEquals(3, service.listSavedLocationsCallCount)
        }

    @Test
    fun `deleting a saved location returns no content on success`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        savedLocationRoutes(
                            FakeSavedLocationService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response = client.delete("/api/v1/saved-locations/1") { bearerAuth(token) }

            assertEquals(HttpStatusCode.NoContent, response.status)
        }

    @Test
    fun `deleting someone else's saved location returns not found`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSavedLocationService()
            service.deleteSavedLocationResult = AppResult.Error(SavedLocationError.NOT_FOUND)
            application {
                installTestModules()
                routing {
                    apiV1 {
                        savedLocationRoutes(
                            service,
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response = client.delete("/api/v1/saved-locations/1") { bearerAuth(token) }

            assertEquals(HttpStatusCode.NotFound, response.status)
        }

    @Test
    fun `deleting a saved location with invalid or non-positive id fails fast with 400`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSavedLocationService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        savedLocationRoutes(
                            service,
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            listOf("not-a-number", "0", "-1").forEach { badId ->
                val response = client.delete("/api/v1/saved-locations/$badId") { bearerAuth(token) }
                assertEquals(HttpStatusCode.BadRequest, response.status)
                assertEquals(
                    "INVALID_SAVED_LOCATION_ID",
                    Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code,
                )
            }
        }

    @Test
    fun `unverified buyer and vendor receive 403 EMAIL_NOT_VERIFIED on saved location routes`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSavedLocationService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        savedLocationRoutes(
                            service,
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { false },
                        )
                    }
                }
            }

            listOf("BUYER", "VENDOR").forEach { role ->
                val token = testAccessTokenFor(userId = 1, role = role)
                val createResponse =
                    postJson(
                        "/api/v1/saved-locations",
                        """{"label":"Home","latitude":47.4979,"longitude":19.0402,"radiusKm":2.5}""",
                    ) {
                        bearerAuth(token)
                        header("Idempotency-Key", UUID.randomUUID().toString())
                    }
                val listResponse = client.get("/api/v1/saved-locations") { bearerAuth(token) }
                val deleteResponse = client.delete("/api/v1/saved-locations/1") { bearerAuth(token) }

                listOf(createResponse, listResponse, deleteResponse).forEach { response ->
                    assertEquals(HttpStatusCode.Forbidden, response.status)
                    assertEquals(
                        "EMAIL_NOT_VERIFIED",
                        Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code,
                    )
                }
            }
            assertEquals(0, service.createSavedLocationCallCount)
            assertEquals(0, service.listSavedLocationsCallCount)
        }

    @Test
    fun `creating a saved location past the per-user limit returns 409 Conflict`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeSavedLocationService()
            service.createSavedLocationResult = AppResult.Error(SavedLocationError.LIMIT_REACHED)
            application {
                installTestModules()
                routing {
                    apiV1 {
                        savedLocationRoutes(
                            service,
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                postJson(
                    "/api/v1/saved-locations",
                    """{"label":"Overflow","latitude":47.4979,"longitude":19.0402,"radiusKm":2.5}""",
                ) {
                    bearerAuth(testAccessTokenFor(userId = 1))
                    header("Idempotency-Key", UUID.randomUUID().toString())
                }

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals("LIMIT_REACHED", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
        }
}
