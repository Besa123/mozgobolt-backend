/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.routing

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.JoinedAtIdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.pageResultFromOversized
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.core.routing.pagination.PaginatedResponseDto
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.testPaginationCursorCodec
import com.mozgobolt.feature.company.domain.CompanyExportService
import com.mozgobolt.feature.company.domain.CompanyService
import com.mozgobolt.feature.company.domain.model.Company
import com.mozgobolt.feature.company.domain.model.CompanyDataExport
import com.mozgobolt.feature.company.domain.model.CompanyDetail
import com.mozgobolt.feature.company.domain.model.CompanyError
import com.mozgobolt.feature.company.domain.model.CompanyExportDetails
import com.mozgobolt.feature.company.domain.model.CompanyExportMembership
import com.mozgobolt.feature.company.domain.model.CompanyExportShiftSummary
import com.mozgobolt.feature.company.domain.model.CompanyExportVehicle
import com.mozgobolt.feature.company.domain.model.CompanyMemberSummary
import com.mozgobolt.feature.company.domain.model.CompanyMembershipSummary
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.domain.model.EU_DATA_ACT_PORTABILITY_NOTICE
import com.mozgobolt.feature.company.domain.model.UpdateCompanyCommand
import com.mozgobolt.feature.company.routing.dto.response.CompanyDataExportResponseDto
import com.mozgobolt.feature.company.routing.dto.response.CompanyMembershipResponseDto
import com.mozgobolt.feature.company.routing.dto.response.CompanyResponseDto
import com.mozgobolt.feature.company.routing.dto.response.InviteCodeResponseDto
import com.mozgobolt.feature.company.routing.dto.response.MyCompanyResponseDto
import com.mozgobolt.feature.user.routing.patchJson
import com.mozgobolt.feature.user.routing.postJson
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompanyRoutesTest {
    private class FakeCompanyService : CompanyService {
        var listCompaniesForUserResult: AppResult<List<CompanyMembershipSummary>, CompanyError> =
            AppResult.Success(emptyList())
        val listCompaniesForUserCalls = mutableListOf<Long>()

        var listMembersResult: AppResult<List<CompanyMemberSummary>, CompanyError> =
            AppResult.Success(emptyList())
        var lastListMembersCall: Pair<Long, Long>? = null
        var joinCompanyCallCount = 0
            private set
        var joinCompanyResult: AppResult<Company, CompanyError> =
            AppResult.Success(
                Company(
                    id = 1L,
                    name = "FamilyFrost",
                    inviteCode = "secret123",
                    createdAt = Instant.now(),
                ),
            )

        var createCompanyCallCount = 0
            private set
        var createCompanyResult: AppResult<Company, CompanyError> =
            AppResult.Success(
                Company(
                    id = 1L,
                    name = "FamilyFrost",
                    inviteCode = "abc123",
                    createdAt = Instant.now(),
                    version = 1L,
                ),
            )
        var getCompanyResult: AppResult<CompanyDetail, CompanyError> =
            AppResult.Success(
                CompanyDetail(
                    company =
                        Company(
                            id = 1L,
                            name = "FamilyFrost",
                            inviteCode = "secret123",
                            createdAt = Instant.now(),
                            version = 2L,
                        ),
                    role = CompanyRole.ADMIN,
                ),
            )
        var lastGetCompanyCall: Pair<Long, Long>? = null
            private set
        var renameCompanyResult: AppResult<Company, CompanyError> =
            AppResult.Success(
                Company(
                    id = 1L,
                    name = "Renamed Company",
                    inviteCode = "abc123",
                    createdAt = Instant.now(),
                    version = 2L,
                ),
            )
        var lastRenameCompanyCall: Triple<Long, Long, String>? = null
            private set
        var lastRenameExpectedVersion: Long? = null
            private set
        var lastUpdateCompanyCommand: UpdateCompanyCommand? = null
            private set
        var updateCompanyResult: AppResult<Company, CompanyError>? = null
        var deleteCompanyResult: AppResult<Unit, CompanyError> = AppResult.Success(Unit)
        var lastDeleteCompanyCall: Pair<Long, Long>? = null
            private set
        var promoteMemberResult: AppResult<Unit, CompanyError> = AppResult.Success(Unit)
        var lastPromoteMemberCall: Triple<Long, Long, Long>? = null
            private set
        var demoteMemberResult: AppResult<Unit, CompanyError> = AppResult.Success(Unit)
        var lastDemoteMemberCall: Triple<Long, Long, Long>? = null
            private set
        var removeMemberResult: AppResult<Unit, CompanyError> = AppResult.Success(Unit)
        var lastRemoveMemberCall: Triple<Long, Long, Long>? = null
            private set
        var leaveCompanyResult: AppResult<Unit, CompanyError> = AppResult.Success(Unit)
        var lastLeaveCompanyCall: Pair<Long, Long>? = null
            private set

        var regenerateInviteCodeCallCount = 0
            private set
        var regenerateInviteCodeResult: AppResult<Company, CompanyError> =
            AppResult.Success(
                Company(
                    id = 1L,
                    name = "FamilyFrost",
                    inviteCode = "newcode1",
                    createdAt = Instant.now(),
                ),
            )
        var currentInviteCodeResult: AppResult<String, CompanyError> = AppResult.Success("current1")
        var verifyAdminAccessResult: AppResult<Unit, CompanyError> = AppResult.Success(Unit)
        var lastCurrentInviteCodeCall: Pair<Long, Long>? = null

        override suspend fun createCompany(
            creatorUserId: Long,
            name: String,
        ): AppResult<Company, CompanyError> {
            createCompanyCallCount++
            return createCompanyResult
        }

        override suspend fun getCompany(
            userId: Long,
            companyId: Long,
        ): AppResult<CompanyDetail, CompanyError> {
            lastGetCompanyCall = userId to companyId
            return getCompanyResult
        }

        override suspend fun joinCompany(
            userId: Long,
            inviteCode: String,
        ): AppResult<Company, CompanyError> {
            joinCompanyCallCount++
            return joinCompanyResult
        }

        override suspend fun updateCompany(command: UpdateCompanyCommand): AppResult<Company, CompanyError> {
            lastUpdateCompanyCommand = command
            lastRenameExpectedVersion = command.expectedVersion
            if (command.name is PatchField.Value) {
                lastRenameCompanyCall = Triple(command.adminUserId, command.companyId, command.name.value)
            }
            return updateCompanyResult ?: renameCompanyResult
        }

        override suspend fun deleteCompany(
            adminUserId: Long,
            companyId: Long,
        ): AppResult<Unit, CompanyError> {
            lastDeleteCompanyCall = adminUserId to companyId
            return deleteCompanyResult
        }

        override suspend fun regenerateInviteCode(
            adminUserId: Long,
            companyId: Long,
        ): AppResult<Company, CompanyError> {
            regenerateInviteCodeCallCount++
            return regenerateInviteCodeResult
        }

        override suspend fun getCurrentInviteCode(
            adminUserId: Long,
            companyId: Long,
        ): AppResult<String, CompanyError> {
            lastCurrentInviteCodeCall = adminUserId to companyId
            return currentInviteCodeResult
        }

        override suspend fun verifyAdminAccess(
            adminUserId: Long,
            companyId: Long,
        ): AppResult<Unit, CompanyError> = verifyAdminAccessResult

        override suspend fun listMembers(
            userId: Long,
            companyId: Long,
            maxPageSize: Int,
            cursor: JoinedAtIdKeysetCursor?,
        ): AppResult<PageResult<CompanyMemberSummary>, CompanyError> {
            lastListMembersCall = userId to companyId
            return listMembersResult.map { members ->
                val matching =
                    members
                        .filter { member ->
                            cursor == null ||
                                member.joinedAt.isAfter(cursor.joinedAt) ||
                                (member.joinedAt == cursor.joinedAt && member.membershipId > cursor.id)
                        }.sortedWith(compareBy<CompanyMemberSummary> { it.joinedAt }.thenBy { it.membershipId })
                        .take(maxPageSize + 1)
                pageResultFromOversized(matching, maxPageSize)
            }
        }

        override suspend fun listCompaniesForUser(
            userId: Long,
            maxPageSize: Int,
            cursor: JoinedAtIdKeysetCursor?,
        ): AppResult<PageResult<CompanyMembershipSummary>, CompanyError> {
            listCompaniesForUserCalls += userId
            return listCompaniesForUserResult.map { companies ->
                val matching =
                    companies
                        .filter { company ->
                            cursor == null ||
                                company.joinedAt.isAfter(cursor.joinedAt) ||
                                (company.joinedAt == cursor.joinedAt && company.membershipId > cursor.id)
                        }.sortedWith(compareBy<CompanyMembershipSummary> { it.joinedAt }.thenBy { it.membershipId })
                        .take(maxPageSize + 1)
                pageResultFromOversized(matching, maxPageSize)
            }
        }

        override suspend fun promoteMember(
            adminUserId: Long,
            companyId: Long,
            targetUserId: Long,
        ): AppResult<Unit, CompanyError> {
            lastPromoteMemberCall = Triple(adminUserId, companyId, targetUserId)
            return promoteMemberResult
        }

        override suspend fun demoteMember(
            adminUserId: Long,
            companyId: Long,
            targetUserId: Long,
        ): AppResult<Unit, CompanyError> {
            lastDemoteMemberCall = Triple(adminUserId, companyId, targetUserId)
            return demoteMemberResult
        }

        override suspend fun removeMember(
            adminUserId: Long,
            companyId: Long,
            targetUserId: Long,
        ): AppResult<Unit, CompanyError> {
            lastRemoveMemberCall = Triple(adminUserId, companyId, targetUserId)
            return removeMemberResult
        }

        override suspend fun leaveCompany(
            userId: Long,
            companyId: Long,
        ): AppResult<Unit, CompanyError> {
            lastLeaveCompanyCall = userId to companyId
            return leaveCompanyResult
        }
    }

    private class FakeCompanyExportService : CompanyExportService {
        var exportResult: AppResult<CompanyDataExport, CompanyError> =
            AppResult.Error(CompanyError.COMPANY_NOT_FOUND)
        var lastExportCall: Pair<Long, Long>? = null
            private set

        override suspend fun exportCompanyData(
            adminUserId: Long,
            companyId: Long,
        ): AppResult<CompanyDataExport, CompanyError> {
            lastExportCall = adminUserId to companyId
            return exportResult
        }
    }

    @Test
    fun `joining a company replays the result and never returns its invite code to a member`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            val idempotencyStore = FakeIdempotencyStore()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            idempotencyStore,
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")
            val body = """{"inviteCode":"joincode"}"""

            val first =
                postJson("/api/v1/companies/join", body) {
                    bearerAuth(token)
                    header("Idempotency-Key", "join-key-1")
                }
            val replay =
                postJson("/api/v1/companies/join", body) {
                    bearerAuth(token)
                    header("Idempotency-Key", "join-key-1")
                }

            assertEquals(HttpStatusCode.OK, first.status)
            assertEquals(HttpStatusCode.OK, replay.status)
            assertEquals("true", replay.headers["X-Idempotency-Replayed"])
            assertEquals(1, service.joinCompanyCallCount)
            assertEquals(null, Json.decodeFromString<CompanyResponseDto>(first.bodyAsText()).inviteCode)
            assertEquals(null, Json.decodeFromString<CompanyResponseDto>(replay.bodyAsText()).inviteCode)
            assertEquals(false, first.bodyAsText().contains("secret123"))
        }

    @Test
    fun `company member list includes each member's name and role`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            service.listMembersResult =
                AppResult.Success(
                    listOf(
                        CompanyMemberSummary(userId = 10, name = "Alex Vendor", role = CompanyRole.ADMIN),
                        CompanyMemberSummary(userId = 11, name = "Sam Vendor", role = CompanyRole.MEMBER),
                    ),
                )
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/companies/5/members") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(
                PaginatedResponseDto(
                    data =
                        listOf(
                            CompanyMembershipResponseDto(10, "Alex Vendor", "ADMIN"),
                            CompanyMembershipResponseDto(11, "Sam Vendor", "MEMBER"),
                        ),
                ),
                Json.decodeFromString<PaginatedResponseDto<CompanyMembershipResponseDto>>(response.bodyAsText()),
            )
            assertEquals(
                listOf(false, false),
                Json
                    .parseToJsonElement(response.bodyAsText())
                    .jsonObject["data"]!!
                    .jsonArray
                    .map { "hasActiveShiftInCompany" in it.jsonObject },
            )
        }

    @Test
    fun `company member list serializes admin active-shift status including false`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            service.listMembersResult =
                AppResult.Success(
                    listOf(
                        CompanyMemberSummary(
                            userId = 10,
                            name = "Alex Vendor",
                            role = CompanyRole.ADMIN,
                            hasActiveShiftInCompany = true,
                        ),
                        CompanyMemberSummary(
                            userId = 11,
                            name = "Sam Vendor",
                            role = CompanyRole.MEMBER,
                            hasActiveShiftInCompany = false,
                        ),
                    ),
                )
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/companies/5/members") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(
                listOf(true, false),
                Json
                    .decodeFromString<PaginatedResponseDto<CompanyMembershipResponseDto>>(response.bodyAsText())
                    .data
                    .map { it.hasActiveShiftInCompany },
            )
        }

    @Test
    fun `listing companies returns the caller's memberships without invite codes`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            service.listCompaniesForUserResult =
                AppResult.Success(
                    listOf(
                        CompanyMembershipSummary(
                            companyId = 3,
                            companyName = "First Company",
                            membershipRole = CompanyRole.ADMIN,
                        ),
                        CompanyMembershipSummary(
                            companyId = 8,
                            companyName = "Second Company",
                            membershipRole = CompanyRole.MEMBER,
                        ),
                    ),
                )
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/companies") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(
                PaginatedResponseDto(
                    data =
                        listOf(
                            MyCompanyResponseDto(3, "First Company", "ADMIN"),
                            MyCompanyResponseDto(8, "Second Company", "MEMBER"),
                        ),
                ),
                Json.decodeFromString<PaginatedResponseDto<MyCompanyResponseDto>>(response.bodyAsText()),
            )
            assertEquals(listOf(42L), service.listCompaniesForUserCalls)
        }

    @Test
    fun `listing companies for a vendor with no memberships returns an empty data object`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/companies") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(
                emptyList(),
                Json.decodeFromString<PaginatedResponseDto<MyCompanyResponseDto>>(response.bodyAsText()).data,
            )
            assertFalse("nextPageToken" in Json.parseToJsonElement(response.bodyAsText()).jsonObject)
        }

    @Test
    fun `companies and members pagination traverse pages and reject cross-scope or cross-endpoint tokens`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            val sharedJoinedAt = Instant.parse("2026-01-01T00:00:00Z")
            service.listCompaniesForUserResult =
                AppResult.Success(
                    listOf(
                        CompanyMembershipSummary(
                            3,
                            "First",
                            CompanyRole.ADMIN,
                            membershipId = 1,
                            joinedAt = sharedJoinedAt,
                        ),
                        CompanyMembershipSummary(
                            8,
                            "Second",
                            CompanyRole.MEMBER,
                            membershipId = 2,
                            joinedAt = sharedJoinedAt,
                        ),
                        CompanyMembershipSummary(
                            9,
                            "Third",
                            CompanyRole.MEMBER,
                            membershipId = 3,
                            joinedAt = sharedJoinedAt.plusSeconds(5),
                        ),
                    ),
                )
            service.listMembersResult =
                AppResult.Success(
                    listOf(
                        CompanyMemberSummary(
                            10,
                            "Alex",
                            CompanyRole.ADMIN,
                            membershipId = 11,
                            joinedAt = sharedJoinedAt,
                        ),
                        CompanyMemberSummary(
                            11,
                            "Sam",
                            CompanyRole.MEMBER,
                            membershipId = 12,
                            joinedAt = sharedJoinedAt,
                        ),
                    ),
                )
            val codec = testPaginationCursorCodec()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            codec,
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")

            val companyPage1 = client.get("/api/v1/companies?maxPageSize=2") { bearerAuth(token) }
            val companyDto1 =
                Json.decodeFromString<PaginatedResponseDto<MyCompanyResponseDto>>(companyPage1.bodyAsText())
            assertEquals(listOf(3L, 8L), companyDto1.data.map { it.id })
            val companyCursor = assertNotNull(companyDto1.nextPageToken)

            val companyPage2 =
                client.get("/api/v1/companies?maxPageSize=2&pageToken=$companyCursor") { bearerAuth(token) }
            val companyDto2 =
                Json.decodeFromString<PaginatedResponseDto<MyCompanyResponseDto>>(companyPage2.bodyAsText())
            assertEquals(listOf(9L), companyDto2.data.map { it.id })
            assertNull(companyDto2.nextPageToken)

            val memberPage1 = client.get("/api/v1/companies/5/members?maxPageSize=1") { bearerAuth(token) }
            val memberDto1 =
                Json.decodeFromString<PaginatedResponseDto<CompanyMembershipResponseDto>>(memberPage1.bodyAsText())
            assertEquals(listOf(10L), memberDto1.data.map { it.userId })
            val memberCursor = assertNotNull(memberDto1.nextPageToken)

            val memberPage2 =
                client.get("/api/v1/companies/5/members?maxPageSize=1&pageToken=$memberCursor") { bearerAuth(token) }
            val memberDto2 =
                Json.decodeFromString<PaginatedResponseDto<CompanyMembershipResponseDto>>(memberPage2.bodyAsText())
            assertEquals(listOf(11L), memberDto2.data.map { it.userId })
            assertNull(memberDto2.nextPageToken)

            val crossCompany = client.get("/api/v1/companies/6/members?pageToken=$memberCursor") { bearerAuth(token) }
            assertEquals(HttpStatusCode.BadRequest, crossCompany.status)
            assertEquals("INVALID_PAGE_TOKEN", Json.decodeFromString<ProblemDetails>(crossCompany.bodyAsText()).code)

            val crossEndpoint = client.get("/api/v1/companies/5/members?pageToken=$companyCursor") { bearerAuth(token) }
            assertEquals(HttpStatusCode.BadRequest, crossEndpoint.status)
            assertEquals("INVALID_PAGE_TOKEN", Json.decodeFromString<ProblemDetails>(crossEndpoint.bodyAsText()).code)
        }

    @Test
    fun `listing companies is vendor-only`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/companies") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "BUYER"))
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals(emptyList(), service.listCompaniesForUserCalls)
        }

    @Test
    fun `creating a company twice with the same idempotency key does not call the service twice`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")
            val body = """{"name":"FamilyFrost"}"""

            val first =
                postJson("/api/v1/companies", body) {
                    bearerAuth(token)
                    header("Idempotency-Key", "company-key-1")
                }
            val second =
                postJson("/api/v1/companies", body) {
                    bearerAuth(token)
                    header("Idempotency-Key", "company-key-1")
                }

            assertEquals(HttpStatusCode.Created, first.status)
            assertEquals("\"v1\"", first.headers[HttpHeaders.ETag])
            assertEquals("/api/v1/companies/1", first.headers[HttpHeaders.Location])
            assertEquals(HttpStatusCode.Created, second.status)
            assertEquals("\"v1\"", second.headers[HttpHeaders.ETag])
            assertEquals("/api/v1/companies/1", second.headers[HttpHeaders.Location])
            assertEquals("true", second.headers["X-Idempotency-Replayed"])
            assertEquals(1, service.createCompanyCallCount, "the handler must not run a second time on replay")
        }

    @Test
    fun `creating a company without an idempotency key returns 400 MISSING_IDEMPOTENCY_KEY`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")
            val body = """{"name":"FamilyFrost"}"""

            val response = postJson("/api/v1/companies", body) { bearerAuth(token) }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("MISSING_IDEMPOTENCY_KEY", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, service.createCompanyCallCount)
        }

    @Test
    fun `creating a company with a blank idempotency key returns 400 INVALID_IDEMPOTENCY_KEY`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")
            val body = """{"name":"FamilyFrost"}"""

            val response =
                postJson("/api/v1/companies", body) {
                    bearerAuth(token)
                    header("Idempotency-Key", "   ")
                }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("INVALID_IDEMPOTENCY_KEY", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            assertEquals(0, service.createCompanyCallCount)
        }

    @Test
    fun `regenerating an invite code twice with the same idempotency key does not call the service twice`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            val first =
                client.post("/api/v1/companies/1/invite-code/regenerate") {
                    bearerAuth(token)
                    header("Idempotency-Key", "regen-key-1")
                }
            val second =
                client.post("/api/v1/companies/1/invite-code/regenerate") {
                    bearerAuth(token)
                    header("Idempotency-Key", "regen-key-1")
                }

            assertEquals(HttpStatusCode.OK, first.status)
            assertEquals(HttpStatusCode.OK, second.status)
            assertEquals("true", second.headers["X-Idempotency-Replayed"])
            assertEquals(
                1,
                service.regenerateInviteCodeCallCount,
                "a replayed retry must not mint a second, different code the caller never saw",
            )
        }

    @Test
    fun `demoted admin cannot replay a cached invite code regeneration via Idempotency-Key`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            val first =
                client.post("/api/v1/companies/1/invite-code/regenerate") {
                    bearerAuth(token)
                    header("Idempotency-Key", "regen-key-demoted")
                }
            assertEquals(HttpStatusCode.OK, first.status)

            service.verifyAdminAccessResult = AppResult.Error(CompanyError.NOT_ADMIN)
            val replayedAfterDemotion =
                client.post("/api/v1/companies/1/invite-code/regenerate") {
                    bearerAuth(token)
                    header("Idempotency-Key", "regen-key-demoted")
                }

            assertEquals(HttpStatusCode.Forbidden, replayedAfterDemotion.status)
            assertEquals("NOT_ADMIN", Json.decodeFromString<ProblemDetails>(replayedAfterDemotion.bodyAsText()).code)
            assertNull(replayedAfterDemotion.headers["X-Idempotency-Replayed"])
        }

    @Test
    fun `regenerating an invite code without a key calls the service every time, as normal`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            client.post("/api/v1/companies/1/invite-code/regenerate") { bearerAuth(token) }
            client.post("/api/v1/companies/1/invite-code/regenerate") { bearerAuth(token) }

            assertEquals(
                2,
                service.regenerateInviteCodeCallCount,
                "idempotency is opt-in via the header, never the default",
            )
        }

    @Test
    fun `regenerating an invite code returns the new code from the service`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            service.regenerateInviteCodeResult =
                AppResult.Success(
                    Company(
                        id = 1,
                        name = "FamilyFrost",
                        inviteCode = "brandnew",
                        createdAt = Instant.now(),
                        version = 2L,
                    ),
                )
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            val response =
                client.post("/api/v1/companies/1/invite-code/regenerate") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("\"v2\"", response.headers[HttpHeaders.ETag])
            assertEquals(true, response.bodyAsText().contains("brandnew"))
        }

    @Test
    fun `reading the current invite code returns only the code for the company admin`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            service.currentInviteCodeResult = AppResult.Success("current1")
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/companies/7/invite-code") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(
                InviteCodeResponseDto("current1"),
                Json.decodeFromString<InviteCodeResponseDto>(response.bodyAsText()),
            )
            assertEquals(42L to 7L, service.lastCurrentInviteCodeCall)
            assertEquals("no-store, private", response.headers["Cache-Control"])
        }

    @Test
    fun `reading the current invite code maps a non-admin to forbidden`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            service.currentInviteCodeResult = AppResult.Error(CompanyError.NOT_ADMIN)
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/companies/7/invite-code") {
                    bearerAuth(testAccessTokenFor(userId = 42, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.Forbidden, response.status)
        }

    @Test
    fun `regenerating an invite code as a non-admin is rejected`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            service.regenerateInviteCodeResult = AppResult.Error(CompanyError.NOT_ADMIN)
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            val response =
                client.post("/api/v1/companies/1/invite-code/regenerate") { bearerAuth(token) }

            assertEquals(HttpStatusCode.Forbidden, response.status)
        }

    @Test
    fun `regenerating an invite code for an unknown company is rejected`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            service.regenerateInviteCodeResult = AppResult.Error(CompanyError.COMPANY_NOT_FOUND)
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            val response =
                client.post("/api/v1/companies/999/invite-code/regenerate") { bearerAuth(token) }

            assertEquals(HttpStatusCode.NotFound, response.status)
        }

    @Test
    fun `company and membership mutation routes forward ids and return success statuses`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")

            val renamed =
                patchJson("/api/v1/companies/7", """{"name":"Renamed Company"}""") {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }
            val deleted = client.delete("/api/v1/companies/7") { bearerAuth(token) }
            val promoted = client.post("/api/v1/companies/7/members/9/promote") { bearerAuth(token) }
            val demoted = client.post("/api/v1/companies/7/members/10/demote") { bearerAuth(token) }
            val removed = client.delete("/api/v1/companies/7/members/11") { bearerAuth(token) }
            val left = client.delete("/api/v1/companies/7/members/me") { bearerAuth(token) }

            assertEquals(HttpStatusCode.OK, renamed.status)
            assertEquals("\"v2\"", renamed.headers[HttpHeaders.ETag])
            assertEquals(HttpStatusCode.NoContent, deleted.status)
            assertEquals(HttpStatusCode.NoContent, promoted.status)
            assertEquals("", promoted.bodyAsText())
            assertEquals(HttpStatusCode.NoContent, demoted.status)
            assertEquals("", demoted.bodyAsText())
            assertEquals(HttpStatusCode.NoContent, removed.status)
            assertEquals(HttpStatusCode.NoContent, left.status)
            assertEquals(Triple(42L, 7L, "Renamed Company"), service.lastRenameCompanyCall)
            assertEquals(1L, service.lastRenameExpectedVersion)
            assertEquals(42L to 7L, service.lastDeleteCompanyCall)
            assertEquals(Triple(42L, 7L, 9L), service.lastPromoteMemberCall)
            assertEquals(Triple(42L, 7L, 10L), service.lastDemoteMemberCall)
            assertEquals(Triple(42L, 7L, 11L), service.lastRemoveMemberCall)
            assertEquals(42L to 7L, service.lastLeaveCompanyCall)
        }

    @Test
    fun `company routes map each domain error to its public HTTP status`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")
            service.createCompanyResult = AppResult.Error(CompanyError.ALREADY_MEMBER)
            service.joinCompanyResult = AppResult.Error(CompanyError.INVALID_INVITE_CODE)
            service.renameCompanyResult = AppResult.Error(CompanyError.COMPANY_NOT_FOUND)
            service.regenerateInviteCodeResult = AppResult.Error(CompanyError.NOT_ADMIN)
            service.deleteCompanyResult = AppResult.Error(CompanyError.NOT_A_MEMBER)
            service.listMembersResult = AppResult.Error(CompanyError.TARGET_NOT_A_MEMBER)
            service.demoteMemberResult = AppResult.Error(CompanyError.LAST_ADMIN)

            val create =
                postJson("/api/v1/companies", """{"name":"New Company"}""") {
                    bearerAuth(token)
                    header("Idempotency-Key", UUID.randomUUID().toString())
                }
            val join =
                postJson("/api/v1/companies/join", """{"inviteCode":"invalid"}""") { bearerAuth(token) }
            val rename =
                patchJson("/api/v1/companies/1", """{"name":"Renamed"}""") {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }
            val regenerate = client.post("/api/v1/companies/1/invite-code/regenerate") { bearerAuth(token) }
            val delete = client.delete("/api/v1/companies/1") { bearerAuth(token) }
            val members = client.get("/api/v1/companies/1/members") { bearerAuth(token) }
            val demote = client.post("/api/v1/companies/1/members/2/demote") { bearerAuth(token) }

            assertEquals(HttpStatusCode.Conflict, create.status)
            assertEquals(HttpStatusCode.BadRequest, join.status)
            assertEquals(HttpStatusCode.NotFound, rename.status)
            assertEquals(HttpStatusCode.Forbidden, regenerate.status)
            assertEquals(HttpStatusCode.Forbidden, delete.status)
            assertEquals(HttpStatusCode.NotFound, members.status)
            assertEquals(HttpStatusCode.Conflict, demote.status)

            service.deleteCompanyResult = AppResult.Error(CompanyError.LEGAL_HOLD_ACTIVE)
            val heldDelete = client.delete("/api/v1/companies/1") { bearerAuth(token) }
            assertEquals(HttpStatusCode.Conflict, heldDelete.status)
            assertTrue(heldDelete.bodyAsText().contains("LEGAL_HOLD_ACTIVE"))
        }

    @Test
    fun `invalid company and member path ids are rejected before calling services`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")

            val members = client.get("/api/v1/companies/not-an-id/members") { bearerAuth(token) }
            val rename =
                patchJson("/api/v1/companies/not-an-id", """{"name":"Renamed"}""") { bearerAuth(token) }
            val regenerate =
                client.post("/api/v1/companies/not-an-id/invite-code/regenerate") { bearerAuth(token) }
            val delete = client.delete("/api/v1/companies/not-an-id") { bearerAuth(token) }
            val promote = client.post("/api/v1/companies/1/members/not-an-id/promote") { bearerAuth(token) }
            val remove = client.delete("/api/v1/companies/1/members/not-an-id") { bearerAuth(token) }
            val leave = client.delete("/api/v1/companies/not-an-id/members/me") { bearerAuth(token) }

            listOf(members, rename, regenerate, delete, promote, remove, leave).forEach { response ->
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
            assertEquals(null, service.lastListMembersCall)
            assertEquals(null, service.lastRenameCompanyCall)
            assertEquals(null, service.lastDeleteCompanyCall)
            assertEquals(null, service.lastPromoteMemberCall)
            assertEquals(null, service.lastRemoveMemberCall)
            assertEquals(null, service.lastLeaveCompanyCall)
            assertEquals(0, service.regenerateInviteCodeCallCount)
        }

    @Test
    fun `get company enforces membership, omits invite code for members, and supports ETag revalidation`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            val company =
                Company(
                    id = 5L,
                    name = "FamilyFrost",
                    inviteCode = "secret123",
                    createdAt = Instant.now(),
                    version = 2L,
                )
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val vendorToken = testAccessTokenFor(userId = 42, role = "VENDOR")

            service.getCompanyResult = AppResult.Success(CompanyDetail(company = company, role = CompanyRole.ADMIN))
            val adminResponse = client.get("/api/v1/companies/5") { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.OK, adminResponse.status)
            assertEquals("\"v2\"", adminResponse.headers[HttpHeaders.ETag])
            assertEquals(
                CompanyResponseDto(5L, "FamilyFrost", "secret123"),
                Json.decodeFromString<CompanyResponseDto>(adminResponse.bodyAsText()),
            )

            service.getCompanyResult = AppResult.Success(CompanyDetail(company = company, role = CompanyRole.MEMBER))
            val memberResponse = client.get("/api/v1/companies/5") { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.OK, memberResponse.status)
            assertEquals("\"v2\"", memberResponse.headers[HttpHeaders.ETag])
            assertEquals(
                CompanyResponseDto(5L, "FamilyFrost", null),
                Json.decodeFromString<CompanyResponseDto>(memberResponse.bodyAsText()),
            )
            assertEquals(false, memberResponse.bodyAsText().contains("secret123"))

            val notModified =
                client.get("/api/v1/companies/5") {
                    bearerAuth(vendorToken)
                    header(HttpHeaders.IfNoneMatch, "\"v2\"")
                }
            assertEquals(HttpStatusCode.NotModified, notModified.status)
            assertEquals("\"v2\"", notModified.headers[HttpHeaders.ETag])

            val invalidId = client.get("/api/v1/companies/0") { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.BadRequest, invalidId.status)

            service.getCompanyResult = AppResult.Error(CompanyError.NOT_A_MEMBER)
            val nonMember = client.get("/api/v1/companies/5") { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.Forbidden, nonMember.status)
        }

    @Test
    fun `rename company enforces If-Match preconditions and rejects stale versions with 412`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")
            val body = """{"name":"Renamed Company"}"""

            val missingIfMatch = patchJson("/api/v1/companies/7", body) { bearerAuth(token) }
            assertEquals(HttpStatusCode.PreconditionRequired, missingIfMatch.status)
            assertEquals(
                "PRECONDITION_REQUIRED",
                Json.decodeFromString<ProblemDetails>(missingIfMatch.bodyAsText()).code,
            )
            assertEquals(null, service.lastRenameCompanyCall)

            listOf("W/\"v1\"", "*", "v1").forEach { badTag ->
                val invalidIfMatch =
                    patchJson("/api/v1/companies/7", body) {
                        bearerAuth(token)
                        header(HttpHeaders.IfMatch, badTag)
                    }
                assertEquals(HttpStatusCode.PreconditionFailed, invalidIfMatch.status)
                assertEquals(
                    "PRECONDITION_FAILED",
                    Json.decodeFromString<ProblemDetails>(invalidIfMatch.bodyAsText()).code,
                )
            }
            assertEquals(null, service.lastRenameCompanyCall)

            val succeeded =
                patchJson("/api/v1/companies/7", body) {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }
            assertEquals(HttpStatusCode.OK, succeeded.status)
            assertEquals("\"v2\"", succeeded.headers[HttpHeaders.ETag])

            service.renameCompanyResult = AppResult.Error(CompanyError.PRECONDITION_FAILED)
            val staleRetry =
                patchJson("/api/v1/companies/7", body) {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }
            assertEquals(HttpStatusCode.PreconditionFailed, staleRetry.status)
            assertEquals(
                "PRECONDITION_FAILED",
                Json.decodeFromString<ProblemDetails>(staleRetry.bodyAsText()).code,
            )
        }

    @Test
    fun `unverified vendor receives 403 EMAIL_NOT_VERIFIED on company routes including join`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { false },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")

            val responses =
                listOf(
                    client.get("/api/v1/companies") { bearerAuth(token) },
                    client.get("/api/v1/companies/1") { bearerAuth(token) },
                    client.get("/api/v1/companies/1/invite-code") { bearerAuth(token) },
                    postJson("/api/v1/companies", """{"name":"New Company"}""") {
                        bearerAuth(token)
                        header("Idempotency-Key", UUID.randomUUID().toString())
                    },
                    postJson("/api/v1/companies/join", """{"inviteCode":"joincode"}""") { bearerAuth(token) },
                    client.delete("/api/v1/companies/1") { bearerAuth(token) },
                )

            responses.forEach { response ->
                assertEquals(HttpStatusCode.Forbidden, response.status)
                assertEquals("EMAIL_NOT_VERIFIED", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
            }
            assertEquals(0, service.createCompanyCallCount)
            assertEquals(0, service.joinCompanyCallCount)
        }

    @Test
    fun `POST companies join enforces AUTH_LIMIT of 5 requests per minute`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42, role = "VENDOR")

            val statuses =
                (1..6).map {
                    postJson("/api/v1/companies/join", """{"inviteCode":"joincode"}""") {
                        bearerAuth(token)
                    }.status
                }

            assertEquals(List(5) { HttpStatusCode.OK }, statuses.take(5))
            assertEquals(HttpStatusCode.TooManyRequests, statuses.last())
        }

    @Test
    fun `creating a company when COMPANY_LIMIT_REACHED returns 409 Conflict`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            service.createCompanyResult = AppResult.Error(CompanyError.COMPANY_LIMIT_REACHED)
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                postJson("/api/v1/companies", """{"name":"Capped Company"}""") {
                    bearerAuth(testAccessTokenFor(userId = 1, role = "VENDOR"))
                    header("Idempotency-Key", UUID.randomUUID().toString())
                }

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals("COMPANY_LIMIT_REACHED", Json.decodeFromString<ProblemDetails>(response.bodyAsText()).code)
        }

    @Test
    fun `non-positive path IDs (0 and -1) fail fast with 400 across all company routes`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            FakeCompanyExportService(),
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 1, role = "VENDOR")

            listOf("0", "-1", "+1", "001").forEach { badId ->
                val responses =
                    listOf(
                        client.get("/api/v1/companies/$badId") { bearerAuth(token) },
                        client.get("/api/v1/companies/$badId/invite-code") { bearerAuth(token) },
                        patchJson("/api/v1/companies/$badId", """{"name":"X"}""") {
                            bearerAuth(token)
                            header(HttpHeaders.IfMatch, "\"1\"")
                        },
                        client.post("/api/v1/companies/$badId/invite-code/regenerate") { bearerAuth(token) },
                        client.delete("/api/v1/companies/$badId") { bearerAuth(token) },
                        client.get("/api/v1/companies/$badId/members") { bearerAuth(token) },
                        client.post("/api/v1/companies/$badId/members/2/promote") { bearerAuth(token) },
                        client.post("/api/v1/companies/1/members/$badId/promote") { bearerAuth(token) },
                        client.post("/api/v1/companies/$badId/members/2/demote") { bearerAuth(token) },
                        client.post("/api/v1/companies/1/members/$badId/demote") { bearerAuth(token) },
                        client.delete("/api/v1/companies/$badId/members/2") { bearerAuth(token) },
                        client.delete("/api/v1/companies/1/members/$badId") { bearerAuth(token) },
                        client.delete("/api/v1/companies/$badId/members/me") { bearerAuth(token) },
                    )
                responses.forEach { response ->
                    assertEquals(HttpStatusCode.BadRequest, response.status)
                }
            }
            assertNull(service.lastGetCompanyCall)
            assertNull(service.lastCurrentInviteCodeCall)
            assertNull(service.lastRenameCompanyCall)
            assertEquals(0, service.regenerateInviteCodeCallCount)
            assertNull(service.lastDeleteCompanyCall)
            assertNull(service.lastListMembersCall)
            assertNull(service.lastPromoteMemberCall)
            assertNull(service.lastDemoteMemberCall)
            assertNull(service.lastRemoveMemberCall)
            assertNull(service.lastLeaveCompanyCall)
        }

    @Test
    fun `GET companies id export returns full EU Data Act JSON without inviteCode or member personal contacts`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            val exportService = FakeCompanyExportService()
            val exportedAt = Instant.parse("2026-06-01T10:15:30Z")
            val attestedAt = Instant.parse("2026-05-20T08:00:00Z")
            val createdAt = Instant.parse("2026-01-10T00:00:00Z")
            exportService.exportResult =
                AppResult.Success(
                    CompanyDataExport(
                        exportedAt = exportedAt,
                        dataActNotice = EU_DATA_ACT_PORTABILITY_NOTICE,
                        company =
                            CompanyExportDetails(
                                id = 5L,
                                name = "Pék-Kofa",
                                legalName = "Pék-Kofa Kft.",
                                registeredSeat = "1111 Budapest, Fő u. 1.",
                                taxNumber = "12345678-2-41",
                                registrationNumber = "BP-MB-10",
                                commercialRegisterNumber = "01-09-101010",
                                mozgoboltNoticeAttestedAt = attestedAt,
                                createdAt = createdAt,
                            ),
                        vehicles =
                            listOf(
                                CompanyExportVehicle(
                                    id = 11L,
                                    label = "Furgon 1",
                                    licensePlate = "ABC-123",
                                    hasPicture = true,
                                    isQuarantined = false,
                                    archivedAt = null,
                                    createdAt = createdAt,
                                ),
                            ),
                        memberships =
                            listOf(
                                CompanyExportMembership(
                                    userId = 42L,
                                    role = CompanyRole.ADMIN,
                                    joinedAt = createdAt,
                                ),
                                CompanyExportMembership(
                                    userId = 43L,
                                    role = CompanyRole.MEMBER,
                                    joinedAt = createdAt,
                                ),
                            ),
                        shiftSummaries =
                            listOf(
                                CompanyExportShiftSummary(
                                    assignmentId = 201L,
                                    vehicleId = 11L,
                                    vendorUserId = 43L,
                                    actorCapacity = DriverActorCapacity.EMPLOYEE,
                                    startedAt = createdAt,
                                    endedAt = attestedAt,
                                    shiftDurationSeconds = 3600L,
                                    sharesLocationWithCustomers = true,
                                ),
                            ),
                    ),
                )
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            exportService,
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }

            val response =
                client.get("/api/v1/companies/5/export") {
                    bearerAuth(testAccessTokenFor(userId = 42L, role = "VENDOR"))
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(42L to 5L, exportService.lastExportCall)
            val rawBody = response.bodyAsText()
            assertFalse(rawBody.contains("inviteCode"))
            assertFalse(rawBody.contains("email"))
            assertFalse(rawBody.contains("phoneNumber"))
            assertFalse(rawBody.contains("passwordHash"))

            val dto = Json.decodeFromString<CompanyDataExportResponseDto>(rawBody)
            assertEquals(exportedAt.toString(), dto.exportedAt)
            assertEquals(EU_DATA_ACT_PORTABILITY_NOTICE, dto.dataActNotice)
            assertEquals("Pék-Kofa Kft.", dto.company.legalName)
            assertEquals(attestedAt.toString(), dto.company.mozgoboltNoticeAttestedAt)
            assertEquals(1, dto.vehicles.size)
            assertEquals(2, dto.memberships.size)
            assertEquals(1, dto.shiftSummaries.size)
            assertEquals(3600L, dto.shiftSummaries.single().shiftDurationSeconds)
        }

    @Test
    fun `GET companies id export maps MEMBER to 403, outsider to 404, and enforces guards`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            val exportService = FakeCompanyExportService()
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            exportService,
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val vendorToken = testAccessTokenFor(userId = 42L, role = "VENDOR")
            val buyerToken = testAccessTokenFor(userId = 43L, role = "BUYER")

            exportService.exportResult = AppResult.Error(CompanyError.NOT_COMPANY_ADMIN)
            val memberResponse = client.get("/api/v1/companies/5/export") { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.Forbidden, memberResponse.status)
            assertEquals(
                "NOT_COMPANY_ADMIN",
                Json.decodeFromString<ProblemDetails>(memberResponse.bodyAsText()).code,
            )

            exportService.exportResult = AppResult.Error(CompanyError.COMPANY_NOT_FOUND)
            val outsiderResponse = client.get("/api/v1/companies/5/export") { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.NotFound, outsiderResponse.status)
            assertEquals(
                "COMPANY_NOT_FOUND",
                Json.decodeFromString<ProblemDetails>(outsiderResponse.bodyAsText()).code,
            )

            val buyerResponse = client.get("/api/v1/companies/5/export") { bearerAuth(buyerToken) }
            assertEquals(HttpStatusCode.Forbidden, buyerResponse.status)

            val invalidIdResponse = client.get("/api/v1/companies/0/export") { bearerAuth(vendorToken) }
            assertEquals(HttpStatusCode.BadRequest, invalidIdResponse.status)
        }

    @Test
    fun `PATCH companies id round-trips nullable mozgobolt metadata and rejects NUL or overlong values`() =
        testApplication {
            configureTestEnvironment()
            val service = FakeCompanyService()
            val exportService = FakeCompanyExportService()
            val attestedAt = Instant.parse("2026-06-01T12:00:00Z")
            application {
                installTestModules()
                routing {
                    apiV1 {
                        companyRoutes(
                            service,
                            exportService,
                            FakeIdempotencyStore(),
                            testPaginationCursorCodec(),
                            isUserEmailVerified = { true },
                        )
                    }
                }
            }
            val token = testAccessTokenFor(userId = 42L, role = "VENDOR")

            service.updateCompanyResult =
                AppResult.Success(
                    Company(
                        id = 7L,
                        name = "FamilyFrost",
                        inviteCode = "abc123",
                        createdAt = Instant.parse("2026-01-01T00:00:00Z"),
                        version = 2L,
                        legalName = "FamilyFrost Kft.",
                        registeredSeat = "1111 Budapest, Fő u. 1.",
                        taxNumber = "12345678-2-41",
                        registrationNumber = "BP-MB-1",
                        commercialRegisterNumber = "01-09-123456",
                        mozgoboltNoticeAttestedAt = attestedAt,
                    ),
                )

            val updated =
                patchJson(
                    "/api/v1/companies/7",
                    """
                    {
                      "legalName": "FamilyFrost Kft.",
                      "registeredSeat": "1111 Budapest, Fő u. 1.",
                      "taxNumber": "12345678-2-41",
                      "registrationNumber": "BP-MB-1",
                      "commercialRegisterNumber": "01-09-123456",
                      "isMozgoboltNoticeAttested": true
                    }
                    """.trimIndent(),
                ) {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v1\"")
                }

            assertEquals(HttpStatusCode.OK, updated.status)
            assertEquals("\"v2\"", updated.headers[HttpHeaders.ETag])
            val command = assertNotNull(service.lastUpdateCompanyCommand)
            assertEquals(PatchField.Omitted, command.name)
            assertEquals(PatchField.Value("FamilyFrost Kft."), command.legalName)
            assertEquals(PatchField.Value("1111 Budapest, Fő u. 1."), command.registeredSeat)
            assertEquals(PatchField.Value("12345678-2-41"), command.taxNumber)
            assertEquals(PatchField.Value("BP-MB-1"), command.registrationNumber)
            assertEquals(PatchField.Value("01-09-123456"), command.commercialRegisterNumber)
            assertEquals(PatchField.Value(true), command.mozgoboltNoticeAttested)

            val responseDto = Json.decodeFromString<CompanyResponseDto>(updated.bodyAsText())
            assertEquals("FamilyFrost Kft.", responseDto.legalName)
            assertEquals("1111 Budapest, Fő u. 1.", responseDto.registeredSeat)
            assertEquals("12345678-2-41", responseDto.taxNumber)
            assertEquals("BP-MB-1", responseDto.registrationNumber)
            assertEquals("01-09-123456", responseDto.commercialRegisterNumber)
            assertEquals(attestedAt.toString(), responseDto.mozgoboltNoticeAttestedAt)

            service.updateCompanyResult =
                AppResult.Success(
                    Company(
                        id = 7L,
                        name = "FamilyFrost",
                        inviteCode = "abc123",
                        createdAt = Instant.parse("2026-01-01T00:00:00Z"),
                        version = 3L,
                    ),
                )
            val cleared =
                patchJson(
                    "/api/v1/companies/7",
                    """{"legalName":null,"taxNumber":null,"isMozgoboltNoticeAttested":false}""",
                ) {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v2\"")
                }
            assertEquals(HttpStatusCode.OK, cleared.status)
            val clearCommand = assertNotNull(service.lastUpdateCompanyCommand)
            assertEquals(PatchField.Null, clearCommand.legalName)
            assertEquals(PatchField.Null, clearCommand.taxNumber)
            assertEquals(PatchField.Value(false), clearCommand.mozgoboltNoticeAttested)
            assertNull(Json.decodeFromString<CompanyResponseDto>(cleared.bodyAsText()).legalName)

            val nulPayload =
                patchJson("/api/v1/companies/7", """{"legalName":"Bad\u0000Name"}""") {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v3\"")
                }
            assertEquals(HttpStatusCode.BadRequest, nulPayload.status)
            assertEquals(
                "VALIDATION_FAILED",
                Json.decodeFromString<ProblemDetails>(nulPayload.bodyAsText()).code,
            )

            val overlongTax =
                patchJson("/api/v1/companies/7", """{"taxNumber":"${"1".repeat(33)}"}""") {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v3\"")
                }
            assertEquals(HttpStatusCode.BadRequest, overlongTax.status)

            val nullAttestation =
                patchJson("/api/v1/companies/7", """{"isMozgoboltNoticeAttested":null}""") {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v3\"")
                }
            assertEquals(HttpStatusCode.BadRequest, nullAttestation.status)

            val nullName =
                patchJson("/api/v1/companies/7", """{"name":null}""") {
                    bearerAuth(token)
                    header(HttpHeaders.IfMatch, "\"v3\"")
                }
            assertEquals(HttpStatusCode.BadRequest, nullName.status)
        }
}
