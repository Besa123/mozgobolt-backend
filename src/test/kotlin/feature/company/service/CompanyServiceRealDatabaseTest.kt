/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.service

import com.mozgobolt.core.data.media.MediaDeletionOutboxRepositoryI
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.audit.NoOpSecurityAuditLog
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.feature.company.CompanyTestHarness
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.company.domain.model.Company
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.CompanyError
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.domain.renameCompany
import com.mozgobolt.feature.company.withRealCompanyDatabase
import com.mozgobolt.feature.companyFavorite.data.repository.CompanyFavoriteRepositoryI
import com.mozgobolt.feature.proximityNotification.data.repository.ProximityNotificationRepositoryI
import com.mozgobolt.feature.savedLocation.data.repository.SavedLocationRepositoryI
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleAssignment.service.VehicleAssignmentServiceI
import com.mozgobolt.feature.vehiclePing.data.database.VehiclePingsTable
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationsTable
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationHistoryOutboxRepositoryI
import com.mozgobolt.feature.vehicleTracking.data.repository.VehicleLocationRepositoryI
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.service.H3CellIndexer
import com.mozgobolt.feature.vehicleTracking.service.InMemoryVehicleLocationHub
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The unit tests in [CompanyServiceITest] prove the *service* correctly reacts to
 * [com.mozgobolt.feature.company.domain.CompanyMembershipRepository.addIfAbsent] returning null;
 * this proves the underlying assumption those tests are built on — that a real, concurrent
 * Postgres workload actually produces that outcome via the `UNIQUE(company_id, user_id)` index —
 * rather than trusting it by reasoning alone. Exposed throws outside a transaction in ways
 * invisible to fakes; this is only caught by a real DB (see CLAUDE.md's own note on exactly this
 * class of bug).
 */
class CompanyServiceRealDatabaseTest {
    private data class CompanyDeleteFixture(
        val companyId: Long,
        val survivingCompanyId: Long,
        val vehicleId: Long,
        val assignmentId: Long,
        val savedLocationId: Long,
    )

    @Test
    fun `company member list includes each member's display name and role`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val company =
                harness.service.createCompany(creatorUserId = 1, name = "FamilyFrost").fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )
            harness.service.joinCompany(userId = 2, inviteCode = company.inviteCode).fold(
                onSuccess = {},
                onError = { error("setup failed: $it") },
            )

            val members =
                harness.service.listMembers(userId = 1, companyId = company.id).fold(
                    onSuccess = { it.items },
                    onError = { error("member listing failed: $it") },
                )

            assertEquals(
                listOf(
                    listOf(1L, "Test User One", CompanyRole.ADMIN, false),
                    listOf(2L, "Test User Two", CompanyRole.MEMBER, false),
                ),
                members.map { listOf(it.userId, it.name, it.role, it.hasActiveShiftInCompany) },
            )
            assertTrue(members.all { it.membershipId > 0L })
        }
    }

    @Test
    fun `company rename records a refresh event for every current member`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val company =
                harness.service.createCompany(creatorUserId = 1, name = "Rename Fanout Company").fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )
            harness.service.joinCompany(userId = 2, inviteCode = company.inviteCode).fold(
                onSuccess = {},
                onError = { error("join failed: $it") },
            )
            harness.syncService.recorded.clear()

            val renamed =
                harness.service
                    .renameCompany(
                        adminUserId = 1,
                        companyId = company.id,
                        newName = "Renamed Company",
                        expectedVersion = company.version,
                    ).fold(
                        onSuccess = { it },
                        onError = { error("rename failed: $it") },
                    )
            assertEquals(company.version + 1L, renamed.version)

            harness.service
                .renameCompany(
                    adminUserId = 1,
                    companyId = company.id,
                    newName = "Stale Rename",
                    expectedVersion = company.version,
                ).fold(
                    onSuccess = { error("expected PRECONDITION_FAILED") },
                    onError = { assertEquals(CompanyError.PRECONDITION_FAILED, it) },
                )

            val events =
                harness.syncService.recorded.filter {
                    it.entityType == SyncEntityType.COMPANY &&
                        it.entityId == company.id &&
                        it.operation == SyncOperation.UPSERT
                }
            assertEquals(setOf(1L, 2L), events.map { it.userId }.toSet())
        }
    }

    @Test
    fun `concurrent same-row renameCompany race produces one winner and one precondition failure`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val company =
                harness.service.createCompany(creatorUserId = 1, name = "Race Company").fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )

            val firstLockAcquired = CompletableDeferred<Unit>()
            val secondLockRequested = CompletableDeferred<Unit>()
            val secondLockAcquired = CompletableDeferred<Unit>()
            val releaseFirstLock = CompletableDeferred<Unit>()
            val syncService = FakeSyncService()
            val vehicleRepository = VehicleRepositoryI()
            val vehicleAssignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = VehicleAssignmentRepositoryI(),
                    companyRepository = CompanyRepositoryI(),
                    vehicleRepository = vehicleRepository,
                    membershipRepository = harness.membershipRepository,
                    syncService = syncService,
                    hub = InMemoryVehicleLocationHub(H3CellIndexer()),
                    tx = harness.tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val service =
                CompanyServiceI(
                    companyRepository =
                        CoordinatedCompanyRepository(
                            delegate = CompanyRepositoryI(),
                            firstLockAcquired = firstLockAcquired,
                            secondLockRequested = secondLockRequested,
                            secondLockAcquired = secondLockAcquired,
                            releaseFirstLock = releaseFirstLock,
                        ),
                    membershipRepository = harness.membershipRepository,
                    companyFavoriteRepository = CompanyFavoriteRepositoryI(),
                    vehicleRepository = vehicleRepository,
                    vehicleAssignmentService = vehicleAssignmentService,
                    syncService = syncService,
                    tx = harness.tx,
                    mediaDeletionOutboxRepository = MediaDeletionOutboxRepositoryI(),
                    auditLog = NoOpSecurityAuditLog,
                    idempotencyEraser = {},
                )

            val results =
                coroutineScope {
                    val first =
                        async(Dispatchers.IO) {
                            service.renameCompany(
                                adminUserId = 1,
                                companyId = company.id,
                                newName = "Rename One",
                                expectedVersion = company.version,
                            )
                        }
                    withTimeout(5_000) { firstLockAcquired.await() }

                    val second =
                        async(Dispatchers.IO) {
                            service.renameCompany(
                                adminUserId = 1,
                                companyId = company.id,
                                newName = "Rename Two",
                                expectedVersion = company.version,
                            )
                        }
                    try {
                        withTimeout(5_000) { secondLockRequested.await() }
                        assertNull(withTimeoutOrNull(250) { secondLockAcquired.await() })
                    } finally {
                        releaseFirstLock.complete(Unit)
                    }

                    listOf(first.await(), second.await())
                }

            val winners = results.filterIsInstance<AppResult.Success<Company>>()
            val losers = results.filterIsInstance<AppResult.Error<CompanyError>>()
            assertEquals(1, winners.size)
            assertEquals(2L, winners.single().data.version)
            assertEquals(1, losers.size)
            assertEquals(CompanyError.PRECONDITION_FAILED, losers.single().errorType)
            assertEquals(1, syncService.recorded.size)
            assertEquals(SyncEntityType.COMPANY, syncService.recorded.single().entityType)
            assertEquals(company.id, syncService.recorded.single().entityId)
            assertEquals(SyncOperation.UPSERT, syncService.recorded.single().operation)
            assertEquals(2L, harness.tx.transactional { CompanyRepositoryI().findById(company.id)?.version })
        }
    }

    @Test
    fun `getCompany enforces membership, exposes role, and bumps version on role change`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val company =
                harness.service.createCompany(creatorUserId = 1, name = "Detail Company").fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )
            harness.service.joinCompany(userId = 2, inviteCode = company.inviteCode).fold(
                onSuccess = {},
                onError = { error("join failed: $it") },
            )

            val adminDetail =
                harness.service.getCompany(userId = 1, companyId = company.id).fold(
                    onSuccess = { it },
                    onError = { error("admin getCompany failed: $it") },
                )
            assertEquals(CompanyRole.ADMIN, adminDetail.role)
            assertEquals(company.inviteCode, adminDetail.company.inviteCode)
            assertEquals(1L, adminDetail.company.version)

            val memberDetail =
                harness.service.getCompany(userId = 2, companyId = company.id).fold(
                    onSuccess = { it },
                    onError = { error("member getCompany failed: $it") },
                )
            assertEquals(CompanyRole.MEMBER, memberDetail.role)
            assertEquals(1L, memberDetail.company.version)

            harness.service.getCompany(userId = 3, companyId = company.id).fold(
                onSuccess = { error("expected non-member rejection") },
                onError = { assertEquals(CompanyError.NOT_A_MEMBER, it) },
            )

            harness.service.promoteMember(adminUserId = 1, companyId = company.id, targetUserId = 2).fold(
                onSuccess = {},
                onError = { error("promote failed: $it") },
            )
            val promotedDetail =
                harness.service.getCompany(userId = 2, companyId = company.id).fold(
                    onSuccess = { it },
                    onError = { error("promoted getCompany failed: $it") },
                )
            assertEquals(CompanyRole.ADMIN, promotedDetail.role)
            assertEquals(2L, promotedDetail.company.version)

            harness.service.demoteMember(adminUserId = 1, companyId = company.id, targetUserId = 2).fold(
                onSuccess = {},
                onError = { error("demote failed: $it") },
            )
            val demotedDetail =
                harness.service.getCompany(userId = 2, companyId = company.id).fold(
                    onSuccess = { it },
                    onError = { error("demoted getCompany failed: $it") },
                )
            assertEquals(CompanyRole.MEMBER, demotedDetail.role)
            assertEquals(3L, demotedDetail.company.version)
        }
    }

    @Test
    fun `admin member list scopes active shift status to the requested company`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val company =
                harness.service.createCompany(creatorUserId = 1, name = "Target Company").fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )
            val otherCompany =
                harness.service.createCompany(creatorUserId = 1, name = "Other Company").fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )
            listOf(company, otherCompany).forEach { memberCompany ->
                harness.service.joinCompany(userId = 2, inviteCode = memberCompany.inviteCode).fold(
                    onSuccess = {},
                    onError = { error("setup failed: $it") },
                )
            }

            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val activeElsewhereAssignmentId =
                harness.tx.transactional {
                    val targetVehicle =
                        checkNotNull(
                            vehicleRepository.create(
                                companyId = company.id,
                                label = "Target Van",
                                licensePlate = "TARGET-1",
                            ),
                        )
                    val endedTargetAssignment =
                        checkNotNull(
                            assignmentRepository.startAssignment(
                                vehicleId = targetVehicle.id,
                                vendorUserId = 2,
                                startedAt = Instant.now(),
                            ),
                        )
                    check(assignmentRepository.endAssignment(endedTargetAssignment.id, Instant.now()))

                    val activeTargetAssignment =
                        checkNotNull(
                            assignmentRepository.startAssignment(
                                vehicleId = targetVehicle.id,
                                vendorUserId = 1,
                                startedAt = Instant.now(),
                            ),
                        )
                    val otherVehicle =
                        checkNotNull(
                            vehicleRepository.create(
                                companyId = otherCompany.id,
                                label = "Other Van",
                                licensePlate = "OTHER-1",
                            ),
                        )
                    val activeElsewhereAssignment =
                        checkNotNull(
                            assignmentRepository.startAssignment(
                                vehicleId = otherVehicle.id,
                                vendorUserId = 2,
                                startedAt = Instant.now(),
                            ),
                        )

                    check(activeTargetAssignment.isActive)
                    activeElsewhereAssignment.id
                }

            val adminView =
                harness.service.listMembers(userId = 1, companyId = company.id).fold(
                    onSuccess = { it.items },
                    onError = { error("admin member listing failed: $it") },
                )
            assertEquals(
                mapOf(1L to true, 2L to false),
                adminView.associate { it.userId to it.hasActiveShiftInCompany },
            )

            val memberView =
                harness.service.listMembers(userId = 2, companyId = company.id).fold(
                    onSuccess = { it.items },
                    onError = { error("member listing failed: $it") },
                )
            assertEquals(listOf(null, null), memberView.map { it.hasActiveShiftInCompany })

            harness.tx.transactional {
                check(assignmentRepository.endAssignment(activeElsewhereAssignmentId, Instant.now()))
            }
            val afterShiftEnds =
                harness.service.listMembers(userId = 1, companyId = company.id).fold(
                    onSuccess = { it.items },
                    onError = { error("member listing failed: $it") },
                )
            assertEquals(false, afterShiftEnds.single { it.userId == 2L }.hasActiveShiftInCompany)
        }
    }

    @Test
    fun `deleting a company cascades its memberships but preserves other memberships for the same user`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val companyToDelete =
                harness.service.createCompany(creatorUserId = 1, name = "Deleted Company").fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )
            val survivingCompany =
                harness.service.createCompany(creatorUserId = 2, name = "Surviving Company").fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )
            harness.service.joinCompany(userId = 1, inviteCode = survivingCompany.inviteCode).fold(
                onSuccess = {},
                onError = { error("setup failed: $it") },
            )

            harness.service.deleteCompany(adminUserId = 1, companyId = companyToDelete.id).fold(
                onSuccess = {},
                onError = { error("delete failed: $it") },
            )

            assertNull(harness.tx.transactional { harness.membershipRepository.find(companyToDelete.id, 1) })
            assertNotNull(harness.tx.transactional { harness.membershipRepository.find(survivingCompany.id, 1) })
            assertEquals(
                listOf(Triple(survivingCompany.id, "Surviving Company", CompanyRole.MEMBER)),
                harness.service
                    .listCompaniesForUser(1)
                    .fold(
                        onSuccess = { it.items },
                        onError = { error("company listing failed: $it") },
                    ).map { Triple(it.companyId, it.companyName, it.membershipRole) },
            )
        }
    }

    @Test
    fun `deleting a company cascades its fleet session telemetry and favorites without deleting user data`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val fixture = seedCompanyDeletion(harness)
            harness.service.deleteCompany(adminUserId = 1, companyId = fixture.companyId).fold(
                onSuccess = {},
                onError = { error("delete failed: $it") },
            )
            assertCompanyDeletionEffects(harness, fixture)
        }
    }

    @Test
    fun `listing companies reads the user's memberships and roles from the database`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val adminCompany =
                harness.service.createCompany(creatorUserId = 1, name = "Admin Company").fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )
            val memberCompany =
                harness.service.createCompany(creatorUserId = 2, name = "Member Company").fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )
            harness.service.joinCompany(userId = 1, inviteCode = memberCompany.inviteCode).fold(
                onSuccess = {},
                onError = { error("setup failed: $it") },
            )

            val companies =
                harness.service.listCompaniesForUser(1).fold(
                    onSuccess = { it.items },
                    onError = { error("company listing failed: $it") },
                )

            assertEquals(
                listOf(
                    Triple(adminCompany.id, "Admin Company", CompanyRole.ADMIN),
                    Triple(memberCompany.id, "Member Company", CompanyRole.MEMBER),
                ),
                companies.map { Triple(it.companyId, it.companyName, it.membershipRole) },
            )
            assertTrue(companies.all { it.membershipId > 0L })
        }
    }

    @Test
    fun `only company admins can read the current invite code from PostgreSQL`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val company =
                harness.service.createCompany(creatorUserId = 1, name = "Invite Code Company").fold(
                    onSuccess = { it },
                    onError = { error("company creation failed: $it") },
                )
            harness.service.joinCompany(userId = 2, inviteCode = company.inviteCode).fold(
                onSuccess = {},
                onError = { error("company join failed: $it") },
            )

            val adminCode =
                harness.service.getCurrentInviteCode(adminUserId = 1, companyId = company.id).fold(
                    onSuccess = { it },
                    onError = { error("admin should read the current invite code: $it") },
                )
            assertEquals(company.inviteCode, adminCode)

            val memberResult =
                harness.service.getCurrentInviteCode(adminUserId = 2, companyId = company.id).fold(
                    onSuccess = { error("a regular member must not read the invite code") },
                    onError = { it },
                )
            assertEquals(CompanyError.NOT_ADMIN, memberResult)

            val nonMemberResult =
                harness.service.getCurrentInviteCode(adminUserId = 3, companyId = company.id).fold(
                    onSuccess = { error("a non-member must not read the invite code") },
                    onError = { it },
                )
            assertEquals(CompanyError.NOT_A_MEMBER, nonMemberResult)
        }
    }

    @Test
    fun `two concurrent joins with the same invite code for the same user only ever produce one winner`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val company =
                harness.service.createCompany(creatorUserId = 1, name = "FamilyFrost").fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )

            val results =
                coroutineScope {
                    val first = async { harness.service.joinCompany(userId = 2, inviteCode = company.inviteCode) }
                    val second = async { harness.service.joinCompany(userId = 2, inviteCode = company.inviteCode) }
                    listOf(first.await(), second.await())
                }

            val successes = results.count { it is AppResult.Success }
            val alreadyMember =
                results.count { it is AppResult.Error && it.errorType == CompanyError.ALREADY_MEMBER }
            assertEquals(1, successes, "exactly one concurrent join should win: $results")
            assertEquals(1, alreadyMember, "the loser must see a clean ALREADY_MEMBER, not crash: $results")

            val membership = harness.tx.transactional { harness.membershipRepository.find(company.id, 2) }
            assertNotNull(membership, "the user must end up a member exactly once, regardless of which call won")
        }
    }

    @Test
    fun `concurrent admin demotion and self-removal serialize so the company retains an admin`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val company =
                harness.service.createCompany(creatorUserId = 1, name = "FamilyFrost").fold(
                    onSuccess = { it },
                    onError = { error("setup failed: $it") },
                )
            harness.service.joinCompany(userId = 2, inviteCode = company.inviteCode).fold(
                onSuccess = {},
                onError = { error("setup failed: $it") },
            )
            harness.service.promoteMember(adminUserId = 1, companyId = company.id, targetUserId = 2).fold(
                onSuccess = {},
                onError = { error("setup failed: $it") },
            )

            val firstLockAcquired = CompletableDeferred<Unit>()
            val secondLockRequested = CompletableDeferred<Unit>()
            val secondLockAcquired = CompletableDeferred<Unit>()
            val releaseFirstLock = CompletableDeferred<Unit>()
            val companyRepository =
                CoordinatedCompanyRepository(
                    delegate = CompanyRepositoryI(),
                    firstLockAcquired = firstLockAcquired,
                    secondLockRequested = secondLockRequested,
                    secondLockAcquired = secondLockAcquired,
                    releaseFirstLock = releaseFirstLock,
                )
            val vehicleRepository = VehicleRepositoryI()
            val vehicleAssignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = VehicleAssignmentRepositoryI(),
                    companyRepository = CompanyRepositoryI(),
                    vehicleRepository = vehicleRepository,
                    membershipRepository = harness.membershipRepository,
                    syncService = FakeSyncService(),
                    hub = InMemoryVehicleLocationHub(H3CellIndexer()),
                    tx = harness.tx,
                    vehicleLocationRepository = VehicleLocationRepositoryI(),
                    vehicleLocationHistoryOutboxRepository = VehicleLocationHistoryOutboxRepositoryI(),
                )
            val service =
                CompanyServiceI(
                    companyRepository = companyRepository,
                    membershipRepository = harness.membershipRepository,
                    companyFavoriteRepository = CompanyFavoriteRepositoryI(),
                    vehicleRepository = vehicleRepository,
                    vehicleAssignmentService = vehicleAssignmentService,
                    syncService = FakeSyncService(),
                    tx = harness.tx,
                    mediaDeletionOutboxRepository = MediaDeletionOutboxRepositoryI(),
                    auditLog = NoOpSecurityAuditLog,
                    idempotencyEraser = {},
                )

            val results =
                coroutineScope {
                    val first =
                        async(Dispatchers.IO) {
                            service.demoteMember(adminUserId = 1, companyId = company.id, targetUserId = 1)
                        }
                    withTimeout(5_000) { firstLockAcquired.await() }

                    val second =
                        async(Dispatchers.IO) {
                            service.leaveCompany(userId = 2, companyId = company.id)
                        }
                    try {
                        withTimeout(5_000) { secondLockRequested.await() }
                        assertEquals(
                            null,
                            withTimeoutOrNull(250) { secondLockAcquired.await() },
                            "the second demotion must wait for the first transaction's company-row lock",
                        )
                    } finally {
                        releaseFirstLock.complete(Unit)
                    }

                    listOf(first.await(), second.await())
                }

            assertEquals(
                1,
                results.count { it is AppResult.Success },
                "one demotion should succeed",
            )
            assertEquals(
                1,
                results.count { it is AppResult.Error && it.errorType == CompanyError.LAST_ADMIN },
                "the second demotion must observe the first committed demotion",
            )
            assertEquals(1, harness.tx.transactional { harness.membershipRepository.countAdmins(company.id) })
            assertEquals(
                CompanyRole.MEMBER,
                harness.tx.transactional { harness.membershipRepository.find(company.id, 1)?.role },
            )
            assertEquals(
                CompanyRole.ADMIN,
                harness.tx.transactional { harness.membershipRepository.find(company.id, 2)?.role },
            )
        }
    }

    private class CoordinatedCompanyRepository(
        private val delegate: CompanyRepository,
        private val firstLockAcquired: CompletableDeferred<Unit>,
        private val secondLockRequested: CompletableDeferred<Unit>,
        private val secondLockAcquired: CompletableDeferred<Unit>,
        private val releaseFirstLock: CompletableDeferred<Unit>,
    ) : CompanyRepository by delegate {
        private val lockCallCount = AtomicInteger()

        override suspend fun findByIdForUpdate(companyId: Long): Company? {
            val callNumber = lockCallCount.incrementAndGet()
            if (callNumber == 2) secondLockRequested.complete(Unit)

            val company = delegate.findByIdForUpdate(companyId)
            when (callNumber) {
                1 -> {
                    firstLockAcquired.complete(Unit)
                    releaseFirstLock.await()
                }

                2 -> {
                    secondLockAcquired.complete(Unit)
                }

                else -> {
                    error("Unexpected company lock call $callNumber")
                }
            }

            return company
        }
    }

    private suspend fun seedCompanyDeletion(harness: CompanyTestHarness): CompanyDeleteFixture {
        val companyToDelete =
            harness.service.createCompany(creatorUserId = 1, name = "Deleted Company").fold(
                onSuccess = { it },
                onError = { error("setup failed: $it") },
            )
        val survivingCompany =
            harness.service.createCompany(creatorUserId = 1, name = "Surviving Company").fold(
                onSuccess = { it },
                onError = { error("setup failed: $it") },
            )
        harness.service.joinCompany(userId = 2, inviteCode = companyToDelete.inviteCode).fold(
            onSuccess = {},
            onError = { error("setup failed: $it") },
        )

        val vehicleRepository = VehicleRepositoryI()
        val assignmentRepository = VehicleAssignmentRepositoryI()
        val favoriteRepository = CompanyFavoriteRepositoryI()
        val savedLocationRepository = SavedLocationRepositoryI()
        val proximityNotificationRepository = ProximityNotificationRepositoryI()
        val locationRepository = VehicleLocationRepositoryI()
        val now = Instant.now()
        val cellIndexer = H3CellIndexer()
        val (vehicleId, assignmentId, savedLocationId) =
            harness.tx.transactional {
                val vehicle =
                    checkNotNull(
                        vehicleRepository
                            .create(
                                companyId = companyToDelete.id,
                                label = "Family Truck",
                                licensePlate = "DELETE-CASCADE",
                            ),
                    )
                val assignment =
                    checkNotNull(
                        assignmentRepository.startAssignment(
                            vehicleId = vehicle.id,
                            vendorUserId = 2,
                            startedAt = now,
                        ),
                    )
                checkNotNull(favoriteRepository.addIfAbsent(userId = 2, companyId = companyToDelete.id))
                checkNotNull(favoriteRepository.addIfAbsent(userId = 2, companyId = survivingCompany.id))
                val savedLocation =
                    savedLocationRepository.create(
                        userId = 2,
                        label = "Personal home",
                        latitude = 47.4979,
                        longitude = 19.0402,
                        radiusKm = 2.5,
                    )
                proximityNotificationRepository.recordEntryAttempted(
                    buyerUserId = 2,
                    savedLocationId = savedLocation.id,
                    vehicleId = vehicle.id,
                    attemptedAt = now,
                )
                VehiclePingsTable.insert {
                    it[VehiclePingsTable.vehicleId] = vehicle.id
                    it[VehiclePingsTable.buyerUserId] = 2
                    it[VehiclePingsTable.sentAt] = now
                }
                locationRepository.insertAll(
                    listOf(
                        VehicleLocationUpdate(
                            vehicleId = vehicle.id,
                            vendorUserId = 2,
                            latitude = 47.4979,
                            longitude = 19.0402,
                            recordedAt = now,
                            cellId = cellIndexer.cellFor(47.4979, 19.0402),
                            assignmentId = assignment.id,
                        ),
                        VehicleLocationUpdate(
                            vehicleId = vehicle.id,
                            vendorUserId = 2,
                            latitude = 47.5,
                            longitude = 19.1,
                            recordedAt = now.plusSeconds(1),
                            cellId = cellIndexer.cellFor(47.5, 19.1),
                        ),
                    ),
                )

                Triple(vehicle.id, assignment.id, savedLocation.id)
            }

        return CompanyDeleteFixture(
            companyId = companyToDelete.id,
            survivingCompanyId = survivingCompany.id,
            vehicleId = vehicleId,
            assignmentId = assignmentId,
            savedLocationId = savedLocationId,
        )
    }

    private suspend fun assertCompanyDeletionEffects(
        harness: CompanyTestHarness,
        fixture: CompanyDeleteFixture,
    ) {
        val vehicleRepository = VehicleRepositoryI()
        val favoriteRepository = CompanyFavoriteRepositoryI()
        val savedLocationRepository = SavedLocationRepositoryI()
        val proximityNotificationRepository = ProximityNotificationRepositoryI()

        assertNull(harness.tx.transactional { CompanyRepositoryI().findById(fixture.companyId) })
        assertNull(harness.tx.transactional { vehicleRepository.findById(fixture.vehicleId) })
        assertEquals(
            0,
            harness.tx.transactional {
                VehicleAssignmentsTable
                    .selectAll()
                    .where { VehicleAssignmentsTable.id eq fixture.assignmentId }
                    .count()
            },
            "the active assignment must be deleted with its company-owned vehicle",
        )
        assertEquals(
            0,
            harness.tx.transactional {
                VehicleLocationsTable
                    .selectAll()
                    .where { VehicleLocationsTable.vehicleId eq fixture.vehicleId }
                    .count()
            },
            "vehicle history linked to the deleted company fleet must not be orphaned",
        )
        assertEquals(
            0,
            harness.tx.transactional {
                VehiclePingsTable
                    .selectAll()
                    .where { VehiclePingsTable.vehicleId eq fixture.vehicleId }
                    .count()
            },
            "pings must cascade with their vehicle even when the buyer account survives",
        )
        assertNull(harness.tx.transactional { harness.membershipRepository.find(fixture.companyId, 1) })
        assertNull(harness.tx.transactional { harness.membershipRepository.find(fixture.companyId, 2) })
        assertNull(
            harness.tx.transactional {
                proximityNotificationRepository.find(
                    buyerUserId = 2,
                    savedLocationId = fixture.savedLocationId,
                    vehicleId = fixture.vehicleId,
                )
            },
            "proximity state must cascade with the vehicle while its user and saved location survive",
        )
        assertEquals(
            listOf(fixture.survivingCompanyId),
            harness.tx.transactional { favoriteRepository.findAllForUser(2) }.map { it.companyId },
            "deleting one company must not remove the same user's favorite for another company",
        )
        val favoriteDeleteEvents =
            harness.syncService.recorded.filter {
                it.entityType == SyncEntityType.COMPANY_FAVORITE && it.operation == SyncOperation.DELETE
            }
        assertEquals(listOf(2L to fixture.companyId), favoriteDeleteEvents.map { it.userId to it.entityId })
        val assignmentDeleteEvents =
            harness.syncService.recorded.filter {
                it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT && it.operation == SyncOperation.DELETE
            }
        assertEquals(listOf(2L to fixture.assignmentId), assignmentDeleteEvents.map { it.userId to it.entityId })
        assertEquals(
            fixture.savedLocationId,
            harness.tx.transactional { savedLocationRepository.findById(fixture.savedLocationId)?.id },
            "a user's saved location is not owned by the company and must survive",
        )
    }

    @Test
    fun `concurrent createCompany requests serialize under user lock and enforce MAX_COMPANIES_PER_USER`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            repeat(CompanyConstraints.MAX_COMPANIES_PER_USER - 1) { index ->
                harness.service.createCompany(creatorUserId = 1, name = "Co $index").fold(
                    onSuccess = {},
                    onError = { error("setup failed at $index: $it") },
                )
            }

            val outcomes =
                coroutineScope {
                    val start = CompletableDeferred<Unit>()
                    val first =
                        async(Dispatchers.IO) {
                            start.await()
                            harness.service.createCompany(creatorUserId = 1, name = "Race A")
                        }
                    val second =
                        async(Dispatchers.IO) {
                            start.await()
                            harness.service.createCompany(creatorUserId = 1, name = "Race B")
                        }
                    start.complete(Unit)
                    listOf(first.await(), second.await())
                }

            assertEquals(1, outcomes.count { it is AppResult.Success })
            assertEquals(
                1,
                outcomes.count { it is AppResult.Error && it.errorType == CompanyError.COMPANY_LIMIT_REACHED },
            )
            assertEquals(
                CompanyConstraints.MAX_COMPANIES_PER_USER,
                harness.tx.transactional { harness.membershipRepository.countCompaniesForUserForUpdate(1) },
            )
        }
    }
}
