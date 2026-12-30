/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.database

import com.mozgobolt.core.data.media.MediaDeletionOutboxRepositoryI
import com.mozgobolt.core.data.security.PasswordServiceImpl
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.audit.NoOpSecurityAuditLog
import com.mozgobolt.core.domain.media.ImageSanitizer
import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.media.SanitizedImage
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.domain.security.VirusScanResult
import com.mozgobolt.core.domain.security.VirusScanner
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.feature.company.data.repository.CompanyMembershipRepositoryI
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.Company
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.CompanyMembershipSummary
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.service.CompanyServiceI
import com.mozgobolt.feature.companyFavorite.data.repository.CompanyFavoriteRepositoryI
import com.mozgobolt.feature.companyFavorite.service.CompanyFavoriteServiceI
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallation
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationError
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.proximityNotification.data.repository.ProximityNotificationRepositoryI
import com.mozgobolt.feature.sync.data.repository.SyncHintOutboxRepositoryI
import com.mozgobolt.feature.sync.data.repository.SyncRepositoryI
import com.mozgobolt.feature.sync.service.SyncServiceI
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.service.AccountDeletionSyncChangePlannerI
import com.mozgobolt.feature.user.service.testUserSessionService
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.service.VehicleServiceI
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleAssignment.service.VehicleAssignmentServiceI
import com.mozgobolt.feature.vehiclePing.data.repository.VehiclePingRepositoryI
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingHub
import com.mozgobolt.feature.vehiclePing.domain.model.VehiclePingNotification
import com.mozgobolt.feature.vehiclePing.service.VehiclePingServiceI
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationHistoryOutboxRepositoryI
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationRepositoryI
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.service.H3CellIndexer
import com.mozgobolt.feature.vehicleTracking.service.InMemoryVehicleLocationHub
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.nio.file.Path
import java.sql.SQLException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class TenantRlsRealDatabaseTest {
    @Test
    fun `vehicles and company_memberships enforce fail-closed RLS under NOBYPASSRLS role`() =
        runBlocking {
            skipIfNoDocker()
            PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine")).use { postgres ->
                postgres.start()
                val runtimeRole = "app_rls_${UUID.randomUUID().toString().replace("-", "").take(10)}"
                val runtimePassword = UUID.randomUUID().toString()

                val adminDataSource =
                    DatabaseFactory.createHikariDataSource(
                        config =
                            AppConfig.Database(
                                url = postgres.jdbcUrl,
                                user = postgres.username,
                                password = postgres.password,
                            ),
                        poolSize = 3,
                    )
                try {
                    DatabaseFactory.runFlywayMigration(adminDataSource)
                    val adminDb = DatabaseFactory.createDatabase(adminDataSource)
                    val seeded =
                        try {
                            seedAndProvisionRuntimeRole(adminDb, runtimeRole, runtimePassword)
                        } finally {
                            TransactionManager.closeAndUnregister(adminDb)
                        }

                    val runtimeDataSource =
                        DatabaseFactory.createHikariDataSource(
                            config =
                                AppConfig.Database(
                                    url = postgres.jdbcUrl,
                                    user = runtimeRole,
                                    password = runtimePassword,
                                ),
                            poolSize = 1,
                        )
                    try {
                        val runtimeDb = DatabaseFactory.createDatabase(runtimeDataSource)
                        try {
                            verifyRawRlsIsolation(runtimeDb, seeded)
                            verifyServicesUnderNoBypassRls(runtimeDb, seeded)
                        } finally {
                            TransactionManager.closeAndUnregister(runtimeDb)
                        }
                    } finally {
                        runtimeDataSource.close()
                    }
                } finally {
                    adminDataSource.close()
                }
            }
        }

    private suspend fun verifyRawRlsIsolation(
        runtimeDb: Database,
        seeded: SeededRlsFixture,
    ) {
        // (a) Unset RLS context returns 0 rows and blocks inserts on vehicles and company_memberships.
        val (unsetVehicles, unsetMemberships) =
            suspendTransaction(db = runtimeDb) {
                clearTenantCompanyIdInCurrentTransaction()
                countRows("vehicles") to countRows("company_memberships")
            }
        assertEquals(0, unsetVehicles)
        assertEquals(0, unsetMemberships)

        assertRlsDenied {
            suspendTransaction(db = runtimeDb) {
                clearTenantCompanyIdInCurrentTransaction()
                execSql(
                    """
                    INSERT INTO vehicles (company_id, created_at, label, license_plate)
                    VALUES (${seeded.companyAId}, now(), 'Blocked', 'BLK-001')
                    """.trimIndent(),
                    StatementType.INSERT,
                )
            }
        }
        assertRlsDenied {
            suspendTransaction(db = runtimeDb) {
                clearTenantCompanyIdInCurrentTransaction()
                execSql(
                    """
                    INSERT INTO company_memberships (company_id, user_id, joined_at, "role")
                    VALUES (${seeded.companyAId}, ${seeded.outsiderUserId}, now(), 'MEMBER')
                    """.trimIndent(),
                    StatementType.INSERT,
                )
            }
        }

        // (b) Company A context sees/mutates only Company A rows and blocks Company B reads/writes.
        val (companyAVehicles, companyAMemberships) =
            suspendTransaction(db = runtimeDb) {
                setTenantCompanyIdInCurrentTransaction(seeded.companyAId)
                countRows("vehicles") to countRows("company_memberships")
            }
        assertEquals(1, companyAVehicles)
        assertEquals(1, companyAMemberships)

        // Verify transaction-local RLS GUCs do not leak across pooled connection reuse.
        val (reusedPoolVehicles, reusedPoolMemberships) =
            suspendTransaction(db = runtimeDb) {
                countRows("vehicles") to countRows("company_memberships")
            }
        assertEquals(0, reusedPoolVehicles, "is_local = true must clear app.rls_scope across pooled reuse")
        assertEquals(0, reusedPoolMemberships, "is_local = true must clear app.rls_scope across pooled reuse")

        val crossCompanyReadCount =
            suspendTransaction(db = runtimeDb) {
                setTenantCompanyIdInCurrentTransaction(seeded.companyAId)
                val bVehicles =
                    countRows("vehicles", whereClause = "company_id = ${seeded.companyBId}")
                val bMembers =
                    countRows("company_memberships", whereClause = "company_id = ${seeded.companyBId}")
                bVehicles to bMembers
            }
        assertEquals(0 to 0, crossCompanyReadCount)

        val (updatedVehicles, deletedMemberships) =
            suspendTransaction(db = runtimeDb) {
                setTenantCompanyIdInCurrentTransaction(seeded.companyAId)
                val updates =
                    execAffectedRowCount(
                        "UPDATE vehicles SET label = 'Hijacked' WHERE company_id = ${seeded.companyBId}",
                    )
                val deletes =
                    execAffectedRowCount(
                        "DELETE FROM company_memberships WHERE company_id = ${seeded.companyBId}",
                    )
                updates to deletes
            }
        assertEquals(0, updatedVehicles, "cross-tenant UPDATE must affect 0 rows under RLS")
        assertEquals(0, deletedMemberships, "cross-tenant DELETE must affect 0 rows under RLS")
        assertRlsDenied {
            suspendTransaction(db = runtimeDb) {
                setTenantCompanyIdInCurrentTransaction(seeded.companyAId)
                execSql(
                    """
                    INSERT INTO vehicles (company_id, created_at, label, license_plate)
                    VALUES (${seeded.companyBId}, now(), 'CrossInsert', 'CRS-001')
                    """.trimIndent(),
                    StatementType.INSERT,
                )
            }
        }

        assertRlsDenied {
            suspendTransaction(db = runtimeDb) {
                clearTenantCompanyIdInCurrentTransaction()
                execSql(
                    "DELETE FROM users WHERE id = ${seeded.companyAUserId}",
                    StatementType.DELETE,
                )
            }
        }

        // (c) System scope permits cross-company reads and Company B remains intact.
        val (systemVehicles, systemMemberships) =
            suspendTransaction(db = runtimeDb) {
                setSystemRlsScopeInCurrentTransaction()
                countRows("vehicles") to countRows("company_memberships")
            }
        assertEquals(2, systemVehicles)
        assertEquals(2, systemMemberships)
        val companyBLabel =
            suspendTransaction(db = runtimeDb) {
                setTenantCompanyIdInCurrentTransaction(seeded.companyBId)
                checkNotNull(
                    TransactionManager.current().exec(
                        stmt = "SELECT label FROM vehicles WHERE company_id = ${seeded.companyBId}",
                        explicitStatementType = StatementType.SELECT,
                    ) { rs -> if (rs.next()) rs.getString(1) else null },
                )
            }
        assertEquals("Truck B", companyBLabel)
    }

    private suspend fun verifyServicesUnderNoBypassRls(
        runtimeDb: Database,
        seeded: SeededRlsFixture,
    ) {
        val tx = ExposedTransactionalRunner(runtimeDb)
        val companyRepo = CompanyRepositoryI()
        val membershipRepo = CompanyMembershipRepositoryI()
        val favoriteRepo = CompanyFavoriteRepositoryI()
        val vehicleRepo = VehicleRepositoryI()
        val assignmentRepo = VehicleAssignmentRepositoryI()
        val syncService = SyncServiceI(SyncRepositoryI(), tx, SyncHintOutboxRepositoryI())
        val cellIndexer = H3CellIndexer()
        val hub = InMemoryVehicleLocationHub(cellIndexer)
        val assignmentService =
            VehicleAssignmentServiceI(
                vehicleAssignmentRepository = assignmentRepo,
                companyRepository = companyRepo,
                vehicleRepository = vehicleRepo,
                membershipRepository = membershipRepo,
                syncService = syncService,
                hub = hub,
                tx = tx,
                vehicleLocationRepository = VehicleLocationRepositoryI(),
                vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
            )
        val companyService =
            CompanyServiceI(
                companyRepository = companyRepo,
                membershipRepository = membershipRepo,
                companyFavoriteRepository = favoriteRepo,
                vehicleRepository = vehicleRepo,
                vehicleAssignmentService = assignmentService,
                syncService = syncService,
                tx = tx,
                mediaDeletionOutboxRepository = MediaDeletionOutboxRepositoryI(),
                auditLog = NoOpSecurityAuditLog,
                idempotencyEraser = {},
            )
        val vehicleService =
            VehicleServiceI(
                companyRepository = companyRepo,
                vehicleRepository = vehicleRepo,
                membershipRepository = membershipRepo,
                vehicleAssignmentService = assignmentService,
                syncService = syncService,
                imageSanitizer =
                    object : ImageSanitizer {
                        override suspend fun sanitize(file: Path) =
                            AppResult.Success(
                                SanitizedImage(
                                    bytes = ByteArray(0),
                                    contentType = "image/jpeg",
                                    width = 1,
                                    height = 1,
                                ),
                            )
                    },
                virusScanner =
                    object : VirusScanner {
                        override suspend fun scan(file: Path): VirusScanResult = VirusScanResult.Clean
                    },
                imageStorage =
                    object : ImageStorage {
                        override suspend fun store(
                            key: String,
                            bytes: ByteArray,
                        ) = Unit

                        override suspend fun read(key: String): ByteArray? = null

                        override suspend fun deleteKeys(keys: List<String>): Set<String> = emptySet()

                        override suspend fun deleteBestEffort(keys: List<String>) = Unit
                    },
                tx = tx,
                mediaDeletionOutboxRepository = MediaDeletionOutboxRepositoryI(),
                vehicleLocationHub = hub,
            )

        val createdCompanyResult = companyService.createCompany(seeded.outsiderUserId, "Runtime RLS Co")
        val createdCompany = assertIs<AppResult.Success<Company>>(createdCompanyResult).data
        val companyId = createdCompany.id

        val createdVehicleResult =
            vehicleService.createVehicle(
                adminUserId = seeded.outsiderUserId,
                companyId = companyId,
                label = "RLS Van",
                licensePlate = "RLS-999",
            )
        val createdVehicle = assertIs<AppResult.Success<Vehicle>>(createdVehicleResult).data

        val linkResult =
            assignmentService.link(
                vendorUserId = seeded.outsiderUserId,
                vehicleId = createdVehicle.id,
                sessionFamilyId = UUID.randomUUID().toString(),
                shareLocationWithCustomers = true,
                expectedCurrentAssignmentId = null,
            )
        val link =
            assertIs<AppResult.Success<com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment>>(
                linkResult,
            ).data
        val now = java.time.Instant.now()
        hub.publish(
            VehicleLocationUpdate(
                vehicleId = createdVehicle.id,
                vendorUserId = seeded.outsiderUserId,
                latitude = 47.4979,
                longitude = 19.0402,
                recordedAt = now,
                receivedAt = now,
                cellId = CellId(cellIndexer.cellFor(47.4979, 19.0402).value),
                sharesLocationWithCustomers = true,
                assignmentId = link.id,
            ),
        )

        // Numeric vehicle lookups are restricted to same-company members; non-members get 404.
        val crossCompanyLookup = vehicleService.findVehicleForViewer(seeded.companyAUserId, createdVehicle.id)
        assertEquals(AppResult.Error(VehicleError.VEHICLE_NOT_FOUND), crossCompanyLookup)
        val memberLookup = vehicleService.findVehicleForViewer(seeded.outsiderUserId, createdVehicle.id)
        assertIs<AppResult.Success<Vehicle>>(memberLookup)
        val alias =
            LiveVehicleAliasCodec.ephemeralFallback().let { codec ->
                val encoded = codec.encode(createdVehicle.id, link.id, now)
                assertEquals(createdVehicle.id, hub.resolveActiveVehicleIdByAlias(encoded, codec))
                encoded
            }
        assertEquals(16, alias.length)

        val myCompanies = companyService.listCompaniesForUser(seeded.outsiderUserId, 20, null)
        val myCompaniesPage = assertIs<AppResult.Success<PageResult<CompanyMembershipSummary>>>(myCompanies).data
        assertEquals(1, myCompaniesPage.items.size)

        val favoriteService =
            CompanyFavoriteServiceI(
                favoriteRepository = favoriteRepo,
                proximityNotificationRepository = ProximityNotificationRepositoryI(),
                companyRepository = companyRepo,
                syncService = syncService,
                tx = tx,
            )
        assertIs<AppResult.Success<*>>(favoriteService.favoriteCompany(seeded.buyerUserId, companyId))
        assertIs<AppResult.Success<*>>(favoriteService.unfavoriteCompany(seeded.buyerUserId, companyId))

        val pingService =
            VehiclePingServiceI(
                pingRepository = VehiclePingRepositoryI(),
                vehicleRepository = vehicleRepo,
                vehicleAssignmentService = assignmentService,
                pingHub =
                    object : VehiclePingHub {
                        override fun publish(
                            vendorUserId: Long,
                            notification: VehiclePingNotification,
                        ) = Unit

                        override fun subscribe(vendorUserId: Long): Flow<VehiclePingNotification> = emptyFlow()
                    },
                deviceInstallationService =
                    object : DeviceInstallationService {
                        override suspend fun registerInstallation(
                            userId: Long,
                            installationId: String,
                            platform: DevicePlatform,
                        ): AppResult<DeviceInstallation, DeviceInstallationError> = error("unused")

                        override suspend fun unregisterInstallation(
                            userId: Long,
                            installationId: String,
                        ): AppResult<Unit, DeviceInstallationError> = AppResult.Success(Unit)

                        override suspend fun unregisterInstallationById(
                            userId: Long,
                            id: Long,
                        ): AppResult<Unit, DeviceInstallationError> = AppResult.Success(Unit)

                        override suspend fun sendPush(
                            userId: Long,
                            data: Map<String, String>,
                        ) = Unit
                    },
                cellIndexer = H3CellIndexer(),
                tx = tx,
                vehicleLocationHub = hub,
            )
        assertIs<AppResult.Success<*>>(
            pingService.ping(
                buyerUserId = seeded.buyerUserId,
                vehicleId = createdVehicle.id,
                latitude = 47.4979,
                longitude = 19.0402,
            ),
        )

        val userRepository = UserRepositoryI()
        val syncPlanner =
            AccountDeletionSyncChangePlannerI(
                membershipRepository = membershipRepo,
                vehicleAssignmentRepository = assignmentRepo,
                vehicleRepository = vehicleRepo,
            )
        val userSessionService =
            testUserSessionService(
                userRepository = userRepository,
                passwordService = PasswordServiceImpl(pepper = seeded.passwordPepper),
                vehicleAssignmentSessionTerminator = assignmentService,
                accountDeletionSyncChangePlanner = syncPlanner::plan,
                syncService = syncService,
                tx = tx,
            )
        assertIs<AppResult.Success<*>>(
            userSessionService.deleteAccount(seeded.buyerUserId, seeded.buyerPlaintextPassword),
        )
        assertNull(tx.transactional { userRepository.findUserById(seeded.buyerUserId) })
    }

    private suspend fun seedAndProvisionRuntimeRole(
        adminDb: Database,
        runtimeRole: String,
        runtimePassword: String,
    ): SeededRlsFixture {
        val pepper = UUID.randomUUID().toString()
        val buyerPassword = UUID.randomUUID().toString()
        val buyerHash = PasswordServiceImpl(pepper = pepper).hashPassword(buyerPassword)
        return suspendTransaction(db = adminDb) {
            val userA = insertUser("rls-a@example.com", UserRole.VENDOR)
            val userB = insertUser("rls-b@example.com", UserRole.VENDOR)
            val outsider = insertUser("rls-outsider@example.com", UserRole.VENDOR)
            val buyer = insertUser("rls-buyer@example.com", UserRole.BUYER, passwordHash = buyerHash)

            val inviteCodeA = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH)
            val inviteCodeB = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH)
            val companyA = insertCompany("Alpha RLS Co", inviteCodeA)
            val companyB = insertCompany("Beta RLS Co", inviteCodeB)
            insertMembership(companyA, userA, CompanyRole.ADMIN)
            insertMembership(companyB, userB, CompanyRole.ADMIN)
            insertVehicle(companyA, "Truck A", "AAA-111")
            insertVehicle(companyB, "Truck B", "BBB-222")

            execSql(
                "CREATE ROLE $runtimeRole LOGIN PASSWORD '$runtimePassword' " +
                    "NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS",
            )
            execSql("GRANT USAGE ON SCHEMA public TO $runtimeRole")
            execSql("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO $runtimeRole")
            execSql("GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO $runtimeRole")

            SeededRlsFixture(
                companyAId = companyA,
                companyBId = companyB,
                companyAUserId = userA,
                outsiderUserId = outsider,
                buyerUserId = buyer,
                buyerPlaintextPassword = buyerPassword,
                passwordPepper = pepper,
            )
        }
    }

    private fun insertUser(
        email: String,
        role: UserRole,
        passwordHash: String = UUID.randomUUID().toString(),
    ): Long =
        UsersTable
            .insertAndGetId { row ->
                row[UsersTable.email] = email
                row[UsersTable.name] = "RLS User"
                row[UsersTable.passwordHash] = passwordHash
                row[UsersTable.role] = role
            }.value

    private fun insertCompany(
        name: String,
        inviteCode: String,
    ): Long =
        checkNotNull(
            TransactionManager.current().exec(
                stmt =
                    """
                    INSERT INTO companies (created_at, name, invite_code)
                    VALUES (now(), '$name', '$inviteCode')
                    RETURNING id
                    """.trimIndent(),
                explicitStatementType = StatementType.SELECT,
            ) { rs -> if (rs.next()) rs.getLong(1) else null },
        )

    private fun insertMembership(
        companyId: Long,
        userId: Long,
        role: CompanyRole,
    ) {
        execSql(
            """
            INSERT INTO company_memberships (company_id, user_id, joined_at, "role")
            VALUES ($companyId, $userId, now(), '${role.name}')
            """.trimIndent(),
            StatementType.INSERT,
        )
    }

    private fun insertVehicle(
        companyId: Long,
        label: String,
        plate: String,
    ) {
        execSql(
            """
            INSERT INTO vehicles (company_id, created_at, label, license_plate)
            VALUES ($companyId, now(), '$label', '$plate')
            """.trimIndent(),
            StatementType.INSERT,
        )
    }

    private fun countRows(
        table: String,
        whereClause: String? = null,
    ): Int {
        val sql =
            if (whereClause == null) {
                "SELECT count(*) FROM $table"
            } else {
                "SELECT count(*) FROM $table WHERE $whereClause"
            }
        return checkNotNull(
            TransactionManager.current().exec(
                stmt = sql,
                explicitStatementType = StatementType.SELECT,
            ) { rs -> if (rs.next()) rs.getInt(1) else null },
        )
    }

    private fun execSql(
        sql: String,
        statementType: StatementType? = null,
    ) {
        TransactionManager.current().exec(stmt = sql, explicitStatementType = statementType)
    }

    private fun execAffectedRowCount(dmlSql: String): Int =
        checkNotNull(
            TransactionManager.current().exec(
                stmt = "WITH mutated AS ($dmlSql RETURNING 1) SELECT count(*) FROM mutated",
                explicitStatementType = StatementType.SELECT,
            ) { rs -> if (rs.next()) rs.getInt(1) else 0 },
        )

    private suspend fun assertRlsDenied(block: suspend () -> Unit) {
        val error = assertFailsWith<ExposedSQLException> { block() }
        assertEquals("42501", (error.cause as? SQLException)?.sqlState)
    }

    private data class SeededRlsFixture(
        val companyAId: Long,
        val companyBId: Long,
        val companyAUserId: Long,
        val outsiderUserId: Long,
        val buyerUserId: Long,
        val buyerPlaintextPassword: String,
        val passwordPepper: String,
    )
}
