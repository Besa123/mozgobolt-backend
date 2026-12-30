/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing

import com.mozgobolt.core.assertMaxQueryCount
import com.mozgobolt.core.captureExecutedSql
import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.data.idempotency.FakeIdempotencyStore
import com.mozgobolt.core.data.media.MediaDeletionOutboxRepositoryI
import com.mozgobolt.core.data.security.PasswordServiceImpl
import com.mozgobolt.core.data.validator.StandardEmailValidator
import com.mozgobolt.core.data.validator.StandardPasswordValidator
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.media.ImageSanitizer
import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.security.PasswordBreachChecker
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.domain.security.VirusScanResult
import com.mozgobolt.core.domain.security.VirusScanner
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.routing.apiV1
import com.mozgobolt.core.routing.pagination.PaginatedResponseDto
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.testAccessTokenFor
import com.mozgobolt.core.testPaginationCursorCodec
import com.mozgobolt.core.testTokenManager
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.data.repository.CompanyMembershipRepositoryI
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.user.data.repository.UserEmailOutboxRepositoryI
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.data.security.UserEmailTokenCipherI
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.service.UserServiceI
import com.mozgobolt.feature.user.service.testUserService
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicle.routing.dto.response.CompanyVehicleResponseDto
import com.mozgobolt.feature.vehicle.routing.dto.response.VehicleAvailability
import com.mozgobolt.feature.vehicle.service.VehicleServiceI
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleAssignment.link
import com.mozgobolt.feature.vehicleAssignment.service.VehicleAssignmentServiceI
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationHistoryOutboxRepositoryI
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationRepositoryI
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class VehicleListBatchQueryRealDatabaseTest {
    private class StatementRecordingTransactionalRunner(
        private val delegate: TransactionalRunner,
    ) : TransactionalRunner by delegate {
        val executedSql = CopyOnWriteArrayList<String>()

        override suspend fun <T> transactional(block: suspend () -> T): T =
            delegate.transactional {
                val (result, sql) = captureExecutedSql(block)
                executedSql.addAll(sql)
                result
            }
    }

    private data class SeededFleet(
        val companyId: Long,
        val adminUserId: Long,
        val memberUserId: Long,
    )

    @Test
    fun `20-vehicle page with 20 active drivers executes at most 3 data queries using StatementInterceptor`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val userRepository = UserRepositoryI()
            val assignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = assignmentRepository,
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = NoOpVehicleLocationHub(),
                    tx = tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val userService = newUserService(userRepository, tx)
            val seeded =
                seedTwentyVehicleFleet(
                    tx = tx,
                    companyRepository = companyRepository,
                    membershipRepository = membershipRepository,
                    vehicleRepository = vehicleRepository,
                    userRepository = userRepository,
                    assignmentService = assignmentService,
                )

            val dtos =
                tx.transactional {
                    setTenantCompanyIdInCurrentTransaction(seeded.companyId)
                    assertMaxQueryCount(max = 3, message = "20-vehicle batch page + assignment + user contact fetch") {
                        // Exclude the RLS set_config call above from the data-query budget by asserting inside:
                        val page = vehicleRepository.findPageByCompany(seeded.companyId, limit = 20, cursor = null)
                        assertEquals(20, page.items.size)
                        page.items.toCompanyResponseDtosWithDriverInfo(
                            vehicleAssignmentService = assignmentService,
                            userService = userService,
                            viewerUserId = seeded.adminUserId,
                            callerRole = CompanyRole.ADMIN,
                        )
                    }
                }

            assertEquals(20, dtos.size)
            assertTrue(dtos.all { it.availability == VehicleAvailability.IN_USE })
            assertTrue(dtos.all { !it.currentDriverName.isNullOrBlank() })
        }
    }

    @Test
    fun `GET company vehicles executes constant queries for 20-vehicle page and hides peers from members`() {
        skipIfNoDocker()

        withRealDatabase { _, baseTx ->
            val recordingTx = StatementRecordingTransactionalRunner(baseTx)
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val userRepository = UserRepositoryI()
            val assignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = assignmentRepository,
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = NoOpVehicleLocationHub(),
                    tx = recordingTx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val vehicleService =
                newVehicleService(
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    assignmentService = assignmentService,
                    tx = recordingTx,
                )
            val userService = newUserService(userRepository, recordingTx)
            val seeded =
                seedTwentyVehicleFleet(
                    baseTx,
                    companyRepository,
                    membershipRepository,
                    vehicleRepository,
                    userRepository,
                    assignmentService,
                )

            testApplication {
                configureTestEnvironment()
                application {
                    installTestModules()
                    routing {
                        apiV1 {
                            vehicleRoutes(
                                VehicleRouteDependencies(
                                    vehicleService = vehicleService,
                                    vehicleAssignmentService = assignmentService,
                                    userService = userService,
                                    idempotencyStore = FakeIdempotencyStore(),
                                    isUserEmailVerified = { true },
                                    paginationCursorCodec = testPaginationCursorCodec(),
                                ),
                            )
                        }
                    }
                }

                recordingTx.executedSql.clear()
                val adminResponse =
                    client.get("/api/v1/companies/${seeded.companyId}/vehicles?maxPageSize=20") {
                        bearerAuth(testAccessTokenFor(userId = seeded.adminUserId, role = "VENDOR"))
                    }
                assertEquals(HttpStatusCode.OK, adminResponse.status)
                val adminPage =
                    Json.decodeFromString<PaginatedResponseDto<CompanyVehicleResponseDto>>(adminResponse.bodyAsText())
                assertEquals(20, adminPage.data.size)
                assertTrue(adminPage.data.all { !it.currentDriverName.isNullOrBlank() })
                val adminEntityQueries =
                    recordingTx.executedSql.filterNot { sql -> "set_config" in sql.lowercase(Locale.ROOT) }
                // 1 membership check + 1 vehicles page + 1 batch assignments + 1 batch users = 4 total
                // (vs 42 statements under the old 2N+1 mapper).
                assertTrue(
                    adminEntityQueries.size <= 4,
                    "Expected <= 4 entity SQL statements for 20-vehicle page, got ${adminEntityQueries.size}:\n" +
                        adminEntityQueries.joinToString("\n"),
                )

                recordingTx.executedSql.clear()
                val memberResponse =
                    client.get("/api/v1/companies/${seeded.companyId}/vehicles?maxPageSize=20") {
                        bearerAuth(testAccessTokenFor(userId = seeded.memberUserId, role = "VENDOR"))
                    }
                assertEquals(HttpStatusCode.OK, memberResponse.status)
                val memberPage =
                    Json.decodeFromString<PaginatedResponseDto<CompanyVehicleResponseDto>>(memberResponse.bodyAsText())
                assertEquals(20, memberPage.data.size)
                val visibleDrivers = memberPage.data.filter { it.currentDriverName != null }
                assertEquals(1, visibleDrivers.size)
                assertEquals("Driver 2", visibleDrivers.single().currentDriverName)
                assertTrue(memberPage.data.all { it.availability == VehicleAvailability.IN_USE })
                val memberEntityQueries =
                    recordingTx.executedSql.filterNot { sql -> "set_config" in sql.lowercase(Locale.ROOT) }
                assertTrue(
                    memberEntityQueries.size <= 4,
                    "Expected <= 4 entity SQL statements for member page, got ${memberEntityQueries.size}:\n" +
                        memberEntityQueries.joinToString("\n"),
                )
                val usersSql =
                    memberEntityQueries.single { sql -> "from users" in sql.lowercase(Locale.ROOT) }
                // Only 1 placeholder '?' for the member's own ID (not 20 placeholders for peers).
                assertEquals(1, usersSql.count { ch -> ch == '?' }, "Expected 1 user ID queried, SQL: $usersSql")
            }
        }
    }

    private suspend fun seedTwentyVehicleFleet(
        tx: TransactionalRunner,
        companyRepository: CompanyRepositoryI,
        membershipRepository: CompanyMembershipRepositoryI,
        vehicleRepository: VehicleRepositoryI,
        userRepository: UserRepositoryI,
        assignmentService: VehicleAssignmentServiceI,
    ): SeededFleet {
        val (companyId, driverIds, vehicleIds) =
            tx.transactional {
                val company =
                    companyRepository.create(
                        name = "Batch Fleet Co",
                        inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                    )
                val drivers =
                    (1..20).map { index ->
                        val created =
                            checkNotNull(
                                userRepository.createUser(
                                    email = "batch-driver-$index-${UUID.randomUUID()}@example.invalid",
                                    password = UUID.randomUUID().toString(),
                                    name = "Driver $index",
                                    role = UserRole.VENDOR,
                                ),
                            )
                        val role = if (index == 1) CompanyRole.ADMIN else CompanyRole.MEMBER
                        membershipRepository.addIfAbsent(company.id, created.id, role)
                        created.id
                    }
                val vehicles =
                    (1..20).map { index ->
                        checkNotNull(vehicleRepository.create(company.id, "Van $index", "BATCH-$index")).id
                    }
                Triple(company.id, drivers, vehicles)
            }

        for (index in vehicleIds.indices) {
            assignmentService
                .link(vendorUserId = driverIds[index], vehicleId = vehicleIds[index])
                .fold(onSuccess = {}, onError = { fail("seed assignment $index failed: $it") })
        }

        return SeededFleet(
            companyId = companyId,
            adminUserId = driverIds[0],
            memberUserId = driverIds[1],
        )
    }

    private fun newUserService(
        userRepository: UserRepositoryI,
        tx: TransactionalRunner,
    ): UserServiceI {
        val pepper = UUID.randomUUID().toString()
        return testUserService(
            userRepository = userRepository,
            passwordService = PasswordServiceImpl(pepper = pepper),
            tokenManager = testTokenManager(),
            passwordValidator = StandardPasswordValidator(PasswordBreachChecker { AppResult.Success(false) }),
            emailValidator = StandardEmailValidator(),
            emailOutboxRepository = UserEmailOutboxRepositoryI(UserEmailTokenCipherI(UUID.randomUUID().toString())),
            appConfig =
                AppConfig(
                    database = AppConfig.Database(url = "unused", user = "unused", password = "unused"),
                    jwt = AppConfig.Jwt(secret = "unused", issuer = "unused", audience = "unused"),
                    security = AppConfig.Security(passwordPepper = pepper),
                    cors = AppConfig.Cors(),
                    email = AppConfig.Email(resendApiKey = ""),
                ),
            syncService = FakeSyncService(),
            tx = tx,
        )
    }

    private fun newVehicleService(
        companyRepository: CompanyRepositoryI,
        vehicleRepository: VehicleRepositoryI,
        membershipRepository: CompanyMembershipRepositoryI,
        assignmentService: VehicleAssignmentServiceI,
        tx: TransactionalRunner,
    ): VehicleServiceI =
        VehicleServiceI(
            companyRepository = companyRepository,
            vehicleRepository = vehicleRepository,
            membershipRepository = membershipRepository,
            vehicleAssignmentService = assignmentService,
            syncService = FakeSyncService(),
            imageSanitizer =
                object : ImageSanitizer {
                    override suspend fun sanitize(file: java.nio.file.Path) = error("unused")
                },
            virusScanner =
                object : VirusScanner {
                    override suspend fun scan(file: java.nio.file.Path): VirusScanResult = VirusScanResult.Clean
                },
            imageStorage =
                object : ImageStorage {
                    override suspend fun store(
                        key: String,
                        bytes: ByteArray,
                    ) = error("unused")

                    override suspend fun read(key: String): ByteArray? = null

                    override suspend fun deleteKeys(keys: List<String>): Set<String> = emptySet()

                    override suspend fun deleteBestEffort(keys: List<String>) = Unit
                },
            tx = tx,
            mediaDeletionOutboxRepository = MediaDeletionOutboxRepositoryI(),
            vehicleLocationHub = NoOpVehicleLocationHub(),
        )
}
