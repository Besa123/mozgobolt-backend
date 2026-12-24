/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.companyFavorite.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.security.AesGcmPaginationCursorCodec
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.MAX_ALLOWED_PAGE_SIZE
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.pagination.pageResultFromOversized
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.routing.pagination.PaginatedResponseDto
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.testPaginationCursorCodec
import com.mozgobolt.feature.companyFavorite.domain.CompanyFavoriteService
import com.mozgobolt.feature.companyFavorite.domain.model.CompanyFavorite
import com.mozgobolt.feature.companyFavorite.domain.model.CompanyFavoriteError
import com.mozgobolt.feature.companyFavorite.routing.dto.response.CompanyFavoriteResponseDto
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes

class CompanyFavoriteRoutesTest {
    private class FakeCompanyFavoriteService : CompanyFavoriteService {
        var favoriteCallCount = 0
            private set
        var lastFavoriteCall: Pair<Long, Long>? = null
            private set
        var unfavoriteCallCount = 0
            private set
        var lastUnfavoriteCall: Pair<Long, Long>? = null
            private set
        var listFavoritesCallCount = 0
            private set
        var lastListFavoritesUserId: Long? = null
            private set
        var lastListFavoritesCall: Triple<Long, Int, IdKeysetCursor?>? = null
            private set
        var favoriteResult: AppResult<Unit, CompanyFavoriteError> = AppResult.Success(Unit)
        var unfavoriteResult: AppResult<Unit, CompanyFavoriteError> = AppResult.Success(Unit)
        var listFavoritesResult: List<CompanyFavorite> = emptyList()

        override suspend fun favoriteCompany(
            userId: Long,
            companyId: Long,
        ): AppResult<Unit, CompanyFavoriteError> {
            favoriteCallCount++
            lastFavoriteCall = userId to companyId
            return favoriteResult
        }

        override suspend fun unfavoriteCompany(
            userId: Long,
            companyId: Long,
        ): AppResult<Unit, CompanyFavoriteError> {
            unfavoriteCallCount++
            lastUnfavoriteCall = userId to companyId
            return unfavoriteResult
        }

        override suspend fun listFavorites(
            userId: Long,
            maxPageSize: Int,
            cursor: IdKeysetCursor?,
        ): PageResult<CompanyFavorite> {
            listFavoritesCallCount++
            lastListFavoritesUserId = userId
            lastListFavoritesCall = Triple(userId, maxPageSize, cursor)
            val matching =
                listFavoritesResult
                    .filter { cursor == null || it.companyId > cursor.id }
                    .sortedBy(CompanyFavorite::companyId)
                    .take(maxPageSize + 1)
            return pageResultFromOversized(matching, maxPageSize)
        }
    }

    private fun testCodec(): PaginationCursorCodec = testPaginationCursorCodec()

    @Test
    fun `favoriting a company returns no content on success`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyFavoriteService()
            application {
                installTestModules()
                routing { apiV1 { companyFavoriteRoutes(service, testCodec(), isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response = client.post("/api/v1/companies/1/favorite") { bearerAuth(token) }

            assertEquals(HttpStatusCode.NoContent, response.status)
            assertEquals(1L to 1L, service.lastFavoriteCall)
        }

    @Test
    fun `favoriting a nonexistent company returns not found`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyFavoriteService()
            service.favoriteResult = AppResult.Error(CompanyFavoriteError.COMPANY_NOT_FOUND)
            application {
                installTestModules()
                routing { apiV1 { companyFavoriteRoutes(service, testCodec(), isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response = client.post("/api/v1/companies/999/favorite") { bearerAuth(token) }

            assertEquals(HttpStatusCode.NotFound, response.status)
        }

    @Test
    fun `favoriting beyond the per-user limit returns conflict`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyFavoriteService()
            service.favoriteResult = AppResult.Error(CompanyFavoriteError.LIMIT_REACHED)
            application {
                installTestModules()
                routing { apiV1 { companyFavoriteRoutes(service, testCodec(), isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response = client.post("/api/v1/companies/1/favorite") { bearerAuth(token) }

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals("LIMIT_REACHED", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
        }

    @Test
    fun `favoriting without a token is unauthorized`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyFavoriteRoutes(
                            FakeCompanyFavoriteService(),
                            testCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response = client.post("/api/v1/companies/1/favorite")

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

    @Test
    fun `unfavoriting a company returns no content`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyFavoriteService()
            application {
                installTestModules()
                routing { apiV1 { companyFavoriteRoutes(service, testCodec(), isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response = client.delete("/api/v1/companies/1/favorite") { bearerAuth(token) }

            assertEquals(HttpStatusCode.NoContent, response.status)
            assertEquals(1L to 1L, service.lastUnfavoriteCall)
        }

    @Test
    fun `listing favorites returns the service's list`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyFavoriteService()
            service.listFavoritesResult =
                listOf(CompanyFavorite(userId = 1, companyId = 42, createdAt = Instant.now()))
            application {
                installTestModules()
                routing { apiV1 { companyFavoriteRoutes(service, testCodec(), isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1, role = "BUYER")

            val response = client.get("/api/v1/favorites") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(
                PaginatedResponseDto(data = listOf(CompanyFavoriteResponseDto(companyId = 42))),
                Json.decodeFromString<PaginatedResponseDto<CompanyFavoriteResponseDto>>(response.bodyAsText()),
            )
            assertEquals(1L, service.lastListFavoritesUserId)
        }

    @Test
    fun `listing empty favorites returns 200 OK with empty data array and no nextPageToken`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyFavoriteService()
            application {
                installTestModules()
                routing { apiV1 { companyFavoriteRoutes(service, testCodec(), isUserEmailVerified = { true }) } }
            }

            val response =
                client.get("/api/v1/favorites") {
                    bearerAuth(testAccessTokenFor(userId = 1, role = "BUYER"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            val json = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(
                emptyList(),
                Json.decodeFromString<PaginatedResponseDto<CompanyFavoriteResponseDto>>(response.bodyAsText()).data,
            )
            assertFalse("nextPageToken" in json)
        }

    @Test
    fun `favorites pagination traverses pages and rejects invalid, tampered, cross-user, or expired tokens`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyFavoriteService()
            service.listFavoritesResult =
                listOf(
                    CompanyFavorite(userId = 1, companyId = 10, createdAt = Instant.now()),
                    CompanyFavorite(userId = 1, companyId = 20, createdAt = Instant.now()),
                    CompanyFavorite(userId = 1, companyId = 30, createdAt = Instant.now()),
                )
            val masterSecret = "${UUID.randomUUID()}-${UUID.randomUUID()}"
            var currentInstant = Instant.parse("2026-01-01T00:00:00Z")
            val mutableClock =
                object : Clock() {
                    override fun getZone() = ZoneOffset.UTC

                    override fun withZone(zone: java.time.ZoneId?) = this

                    override fun instant(): Instant = currentInstant
                }
            val codec = AesGcmPaginationCursorCodec(masterSecret = masterSecret, ttl = 5.minutes, clock = mutableClock)
            application {
                installTestModules()
                routing { apiV1 { companyFavoriteRoutes(service, codec, isUserEmailVerified = { true }) } }
            }
            val user1Token = testAccessTokenFor(userId = 1, role = "BUYER")
            val user2Token = testAccessTokenFor(userId = 2, role = "BUYER")

            val page1 = client.get("/api/v1/favorites?maxPageSize=2") { bearerAuth(user1Token) }
            assertEquals(HttpStatusCode.OK, page1.status)
            val dto1 = Json.decodeFromString<PaginatedResponseDto<CompanyFavoriteResponseDto>>(page1.bodyAsText())
            assertEquals(listOf(10L, 20L), dto1.data.map { it.companyId })
            val nextToken = assertNotNull(dto1.nextPageToken)

            val page2 = client.get("/api/v1/favorites?maxPageSize=2&pageToken=$nextToken") { bearerAuth(user1Token) }
            assertEquals(HttpStatusCode.OK, page2.status)
            val dto2 = Json.decodeFromString<PaginatedResponseDto<CompanyFavoriteResponseDto>>(page2.bodyAsText())
            assertEquals(listOf(30L), dto2.data.map { it.companyId })
            assertNull(dto2.nextPageToken)

            val clamped = client.get("/api/v1/favorites?maxPageSize=999") { bearerAuth(user1Token) }
            assertEquals(HttpStatusCode.OK, clamped.status)
            assertEquals(MAX_ALLOWED_PAGE_SIZE, service.lastListFavoritesCall?.second)

            val crossUser = client.get("/api/v1/favorites?pageToken=$nextToken") { bearerAuth(user2Token) }
            assertEquals(HttpStatusCode.BadRequest, crossUser.status)
            assertEquals("INVALID_PAGE_TOKEN", Json.decodeFromString<ProblemDetails>(crossUser.bodyAsText()).code)

            val mutatedLast = if (nextToken.last() == 'A') 'B' else 'A'
            val tampered =
                client.get("/api/v1/favorites?pageToken=${nextToken.dropLast(1)}$mutatedLast") {
                    bearerAuth(user1Token)
                }
            assertEquals(HttpStatusCode.BadRequest, tampered.status)
            assertEquals("INVALID_PAGE_TOKEN", Json.decodeFromString<ProblemDetails>(tampered.bodyAsText()).code)

            val invalidMaxPageSize = client.get("/api/v1/favorites?maxPageSize=0") { bearerAuth(user1Token) }
            assertEquals(HttpStatusCode.BadRequest, invalidMaxPageSize.status)
            assertEquals(
                "INVALID_PAGINATION_PARAM",
                Json.decodeFromString<ProblemDetails>(invalidMaxPageSize.bodyAsText()).code,
            )

            currentInstant = currentInstant.plusSeconds(301)
            val expired = client.get("/api/v1/favorites?pageToken=$nextToken") { bearerAuth(user1Token) }
            assertEquals(HttpStatusCode.BadRequest, expired.status)
            assertEquals("EXPIRED_PAGE_TOKEN", Json.decodeFromString<ProblemDetails>(expired.bodyAsText()).code)
            assertEquals(3, service.listFavoritesCallCount)
        }

    @Test
    fun `a vendor is also allowed to favorite a company — no role restriction beyond authentication`() =
        testApplication {
            configureTestEnvironment()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyFavoriteRoutes(
                            FakeCompanyFavoriteService(),
                            testCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            val response = client.post("/api/v1/companies/1/favorite") { bearerAuth(token) }

            assertEquals(HttpStatusCode.NoContent, response.status)
        }

    @Test
    fun `unfavoriting a missing company maps to not found`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyFavoriteService()
            service.unfavoriteResult = AppResult.Error(CompanyFavoriteError.COMPANY_NOT_FOUND)
            application {
                installTestModules()
                routing { apiV1 { companyFavoriteRoutes(service, testCodec(), isUserEmailVerified = { true }) } }
            }

            val response =
                client.delete("/api/v1/companies/999/favorite") {
                    bearerAuth(testAccessTokenFor(userId = 1))
                }

            assertEquals(HttpStatusCode.NotFound, response.status)
            assertEquals(1, service.unfavoriteCallCount)
        }

    @Test
    fun `invalid company ids are rejected on both favorite mutation routes`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyFavoriteService()
            application {
                installTestModules()
                routing { apiV1 { companyFavoriteRoutes(service, testCodec(), isUserEmailVerified = { true }) } }
            }
            val token = testAccessTokenFor(userId = 1)

            val invalidIds = listOf("not-a-number", "0", "-1")
            invalidIds.forEach { badId ->
                val favorite =
                    client.post("/api/v1/companies/$badId/favorite") {
                        bearerAuth(token)
                    }
                val unfavorite =
                    client.delete("/api/v1/companies/$badId/favorite") {
                        bearerAuth(token)
                    }

                assertEquals(HttpStatusCode.BadRequest, favorite.status)
                assertEquals(HttpStatusCode.BadRequest, unfavorite.status)
            }
            assertEquals(0, service.favoriteCallCount)
            assertEquals(0, service.unfavoriteCallCount)
        }

    @Test
    fun `listing favorites without authentication is unauthorized`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyFavoriteService()
            application {
                installTestModules()
                routing { apiV1 { companyFavoriteRoutes(service, testCodec(), isUserEmailVerified = { true }) } }
            }

            val response = client.get("/api/v1/favorites")

            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(0, service.listFavoritesCallCount)
        }

    @Test
    fun `unverified buyer and vendor receive 403 EMAIL_NOT_VERIFIED on favorite routes`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyFavoriteService()
            application {
                installTestModules()
                routing { apiV1 { companyFavoriteRoutes(service, testCodec(), isUserEmailVerified = { false }) } }
            }

            listOf("BUYER", "VENDOR").forEach { role ->
                val token = testAccessTokenFor(userId = 1, role = role)
                val responses =
                    listOf(
                        client.post("/api/v1/companies/1/favorite") { bearerAuth(token) },
                        client.delete("/api/v1/companies/1/favorite") { bearerAuth(token) },
                        client.get("/api/v1/favorites") { bearerAuth(token) },
                    )
                responses.forEach { response ->
                    assertEquals(HttpStatusCode.Forbidden, response.status)
                    assertEquals(
                        "EMAIL_NOT_VERIFIED",
                        Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code,
                    )
                }
            }
            assertEquals(0, service.favoriteCallCount)
            assertEquals(0, service.unfavoriteCallCount)
            assertEquals(0, service.listFavoritesCallCount)
        }
}
