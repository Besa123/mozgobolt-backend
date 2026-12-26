/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.service

import com.mozgobolt.core.assertInstantMatchesPostgresPrecision
import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.feature.company.data.repository.CompanyExportRepositoryI
import com.mozgobolt.feature.company.domain.CompanyExportRepository
import com.mozgobolt.feature.company.domain.model.CompanyDataExportSnapshot
import com.mozgobolt.feature.company.domain.model.CompanyError
import com.mozgobolt.feature.company.domain.model.CompanyExportDetails
import com.mozgobolt.feature.company.domain.model.CompanyExportMembership
import com.mozgobolt.feature.company.domain.model.CompanyExportShiftSummary
import com.mozgobolt.feature.company.domain.model.CompanyExportVehicle
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.domain.model.EU_DATA_ACT_PORTABILITY_NOTICE
import com.mozgobolt.feature.company.domain.model.UpdateCompanyCommand
import com.mozgobolt.feature.company.withRealCompanyDatabase
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicleAssignment.data.database.VehicleAssignmentsTable
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleTracking.data.database.VehicleLocationsTable
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class CompanyExportServiceTest {
    private class FakeCompanyExportRepository(
        private val snapshotsByCompanyId: MutableMap<Long, CompanyDataExportSnapshot> = mutableMapOf(),
    ) : CompanyExportRepository {
        var requestedCompanyId: Long? = null
            private set

        override suspend fun findCompanyExportSnapshot(companyId: Long): CompanyDataExportSnapshot? {
            requestedCompanyId = companyId
            return snapshotsByCompanyId[companyId]
        }
    }

    @Test
    fun `admin receives EU Data Act export with notice and structured fleet and shift summaries`() {
        runBlocking {
            val fixedNow = Instant.parse("2026-06-01T10:15:30Z")
            val membershipRepo = FakeCompanyMembershipRepository()
            membershipRepo.addIfAbsent(companyId = 10L, userId = 1L, role = CompanyRole.ADMIN)
            membershipRepo.addIfAbsent(companyId = 10L, userId = 2L, role = CompanyRole.MEMBER)

            val snapshot =
                CompanyDataExportSnapshot(
                    company =
                        CompanyExportDetails(
                            id = 10L,
                            name = "Pék-Kofa",
                            legalName = "Pék-Kofa Kft.",
                            registeredSeat = "1111 Budapest, Fő utca 1.",
                            taxNumber = "12345678-2-41",
                            registrationNumber = "MB-2026-001",
                            commercialRegisterNumber = "01-09-999999",
                            mozgoboltNoticeAttestedAt = Instant.parse("2026-05-01T08:00:00Z"),
                            createdAt = Instant.parse("2026-01-01T00:00:00Z"),
                        ),
                    vehicles =
                        listOf(
                            CompanyExportVehicle(
                                id = 101L,
                                label = "Kenyeres kocsi",
                                licensePlate = "ABC-123",
                                hasPicture = true,
                                isQuarantined = false,
                                archivedAt = null,
                                createdAt = Instant.parse("2026-02-01T00:00:00Z"),
                            ),
                        ),
                    memberships =
                        listOf(
                            CompanyExportMembership(
                                userId = 1L,
                                role = CompanyRole.ADMIN,
                                joinedAt = Instant.parse("2026-01-01T00:00:00Z"),
                            ),
                            CompanyExportMembership(
                                userId = 2L,
                                role = CompanyRole.MEMBER,
                                joinedAt = Instant.parse("2026-01-02T00:00:00Z"),
                            ),
                        ),
                    shiftSummaries =
                        listOf(
                            CompanyExportShiftSummary(
                                assignmentId = 501L,
                                vehicleId = 101L,
                                vendorUserId = 2L,
                                actorCapacity = DriverActorCapacity.EMPLOYEE,
                                startedAt = Instant.parse("2026-05-10T06:00:00Z"),
                                endedAt = Instant.parse("2026-05-10T14:00:00Z"),
                                shiftDurationSeconds = 28_800L,
                                sharesLocationWithCustomers = true,
                            ),
                        ),
                )
            val exportRepo = FakeCompanyExportRepository(mutableMapOf(10L to snapshot))
            val service =
                CompanyExportServiceI(
                    companyExportRepository = exportRepo,
                    membershipRepository = membershipRepo,
                    tx = NoopTransactionalRunner(),
                    clock = Clock.fixed(fixedNow, ZoneOffset.UTC),
                )

            val result = service.exportCompanyData(adminUserId = 1L, companyId = 10L)

            result.fold(
                onSuccess = { export ->
                    assertEquals(fixedNow, export.exportedAt)
                    assertEquals(EU_DATA_ACT_PORTABILITY_NOTICE, export.dataActNotice)
                    assertEquals(snapshot.company, export.company)
                    assertEquals(snapshot.vehicles, export.vehicles)
                    assertEquals(snapshot.memberships, export.memberships)
                    assertEquals(snapshot.shiftSummaries, export.shiftSummaries)
                },
                onError = { fail("expected success, got $it") },
            )
        }
    }

    @Test
    fun `plain member receives NOT_COMPANY_ADMIN without reading company snapshot`() {
        runBlocking {
            val membershipRepo = FakeCompanyMembershipRepository()
            membershipRepo.addIfAbsent(companyId = 10L, userId = 2L, role = CompanyRole.MEMBER)
            val exportRepo = FakeCompanyExportRepository()
            val service =
                CompanyExportServiceI(
                    companyExportRepository = exportRepo,
                    membershipRepository = membershipRepo,
                    tx = NoopTransactionalRunner(),
                )

            val result = service.exportCompanyData(adminUserId = 2L, companyId = 10L)

            result.fold(
                onSuccess = { fail("expected NOT_COMPANY_ADMIN") },
                onError = { assertEquals(CompanyError.NOT_COMPANY_ADMIN, it) },
            )
            assertNull(exportRepo.requestedCompanyId)
        }
    }

    @Test
    fun `non-member receives COMPANY_NOT_FOUND to avoid cross-tenant existence leak`() {
        runBlocking {
            val membershipRepo = FakeCompanyMembershipRepository()
            membershipRepo.addIfAbsent(companyId = 10L, userId = 1L, role = CompanyRole.ADMIN)
            val exportRepo = FakeCompanyExportRepository()
            val service =
                CompanyExportServiceI(
                    companyExportRepository = exportRepo,
                    membershipRepository = membershipRepo,
                    tx = NoopTransactionalRunner(),
                )

            val result = service.exportCompanyData(adminUserId = 99L, companyId = 10L)

            result.fold(
                onSuccess = { fail("expected COMPANY_NOT_FOUND") },
                onError = { assertEquals(CompanyError.COMPANY_NOT_FOUND, it) },
            )
            assertNull(exportRepo.requestedCompanyId)
        }
    }

    @Test
    fun `real PostgreSQL export enforces admin role, RLS scope, and excludes raw GPS breadcrumbs`() {
        skipIfNoDocker()

        withRealCompanyDatabase { harness ->
            val created =
                harness.service.createCompany(creatorUserId = 1L, name = "Mozgóbolt Export Kft.").fold(
                    onSuccess = { it },
                    onError = { error("createCompany failed: $it") },
                )
            harness.service.joinCompany(userId = 2L, inviteCode = created.inviteCode).fold(
                onSuccess = {},
                onError = { error("joinCompany failed: $it") },
            )
            val updated =
                harness.service
                    .updateCompany(
                        UpdateCompanyCommand(
                            adminUserId = 1L,
                            companyId = created.id,
                            legalName = PatchField.Value("Mozgóbolt Kereskedelmi Kft."),
                            registeredSeat = PatchField.Value("6720 Szeged, Kárász u. 5."),
                            taxNumber = PatchField.Value("11223344-2-06"),
                            registrationNumber = PatchField.Value("SZG-MB-42"),
                            commercialRegisterNumber = PatchField.Value("06-09-012345"),
                            mozgoboltNoticeAttested = PatchField.Value(true),
                            expectedVersion = created.version,
                        ),
                    ).fold(
                        onSuccess = { it },
                        onError = { error("updateCompany failed: $it") },
                    )

            val unrelatedCompany =
                harness.service.createCompany(creatorUserId = 2L, name = "Other Tenant").fold(
                    onSuccess = { it },
                    onError = { error("unrelated createCompany failed: $it") },
                )

            val seeded =
                harness.tx.transactional {
                    val vehicleRepo = VehicleRepositoryI()
                    setTenantCompanyIdInCurrentTransaction(created.id)
                    val activeVehicle =
                        checkNotNull(
                            vehicleRepo.create(
                                companyId = created.id,
                                label = "Furgon 1",
                                licensePlate = "AAA-111",
                                pictureUrl = "/api/v1/vehicles/1/picture",
                            ),
                        )
                    val quarantinedVehicle =
                        checkNotNull(
                            vehicleRepo.create(
                                companyId = created.id,
                                label = "Furgon 2",
                                licensePlate = "BBB-222",
                                pictureUrl = null,
                            ),
                        )
                    VehiclesTable.update(where = { VehiclesTable.id eq quarantinedVehicle.id }) {
                        it[quarantinedAt] = Instant.parse("2026-04-10T12:00:00Z")
                        it[quarantineReasonCode] = "DSA_ART16"
                        it[archivedAt] = Instant.parse("2026-04-11T12:00:00Z")
                    }
                    setTenantCompanyIdInCurrentTransaction(unrelatedCompany.id)
                    val otherVehicle =
                        checkNotNull(
                            vehicleRepo.create(
                                companyId = unrelatedCompany.id,
                                label = "Other Vehicle",
                                licensePlate = "ZZZ-999",
                                pictureUrl = null,
                            ),
                        )

                    val startedAt = Instant.now().minusSeconds(9 * 3600)
                    val endedAt = startedAt.plusSeconds(28_800L)
                    val assignmentId =
                        VehicleAssignmentsTable.insertAndGetId {
                            it[vehicleId] = activeVehicle.id
                            it[vendorUserId] = 2L
                            it[VehicleAssignmentsTable.startedAt] = startedAt
                            it[VehicleAssignmentsTable.endedAt] = endedAt
                            it[locationSharingConsentedAt] = startedAt
                            it[actorCapacity] = DriverActorCapacity.CONTRACTOR_SOLE_PROPRIETOR
                            it[shiftDurationSeconds] = 28_800L
                        }.value
                    VehicleLocationsTable.insert {
                        it[VehicleLocationsTable.assignmentId] = assignmentId
                        it[vehicleId] = activeVehicle.id
                        it[vendorUserId] = 2L
                        it[latitude] = BigDecimal("47.4979130")
                        it[longitude] = BigDecimal("19.0402350")
                        it[recordedAt] = startedAt.plusSeconds(60)
                        it[receivedAt] = startedAt.plusSeconds(61)
                        it[locationSequence] = 1L
                        it[cellId] = "891f1d48177ffff"
                        it[idempotencyKey] = UUID.randomUUID().toString()
                    }
                    VehicleAssignmentsTable.insertAndGetId {
                        it[vehicleId] = otherVehicle.id
                        it[vendorUserId] = 2L
                        it[VehicleAssignmentsTable.startedAt] = startedAt
                    }
                    Triple(activeVehicle.id, quarantinedVehicle.id, assignmentId)
                }

            val exportService =
                CompanyExportServiceI(
                    companyExportRepository = CompanyExportRepositoryI(),
                    membershipRepository = harness.membershipRepository,
                    tx = harness.tx,
                )

            val adminExport =
                exportService.exportCompanyData(adminUserId = 1L, companyId = created.id).fold(
                    onSuccess = { it },
                    onError = { error("export failed: $it") },
                )
            assertEquals(EU_DATA_ACT_PORTABILITY_NOTICE, adminExport.dataActNotice)
            assertEquals(created.id, adminExport.company.id)
            assertEquals("Mozgóbolt Kereskedelmi Kft.", adminExport.company.legalName)
            assertEquals("6720 Szeged, Kárász u. 5.", adminExport.company.registeredSeat)
            assertEquals("11223344-2-06", adminExport.company.taxNumber)
            assertEquals("SZG-MB-42", adminExport.company.registrationNumber)
            assertEquals("06-09-012345", adminExport.company.commercialRegisterNumber)
            assertInstantMatchesPostgresPrecision(
                assertNotNull(updated.mozgoboltNoticeAttestedAt),
                assertNotNull(adminExport.company.mozgoboltNoticeAttestedAt),
            )

            assertEquals(listOf(seeded.first, seeded.second), adminExport.vehicles.map { it.id })
            assertTrue(adminExport.vehicles[0].hasPicture)
            assertFalse(adminExport.vehicles[0].isQuarantined)
            assertFalse(adminExport.vehicles[1].hasPicture)
            assertTrue(adminExport.vehicles[1].isQuarantined)
            assertNotNull(adminExport.vehicles[1].archivedAt)

            assertEquals(listOf(1L, 2L), adminExport.memberships.map { it.userId })
            assertEquals(listOf(CompanyRole.ADMIN, CompanyRole.MEMBER), adminExport.memberships.map { it.role })

            val summary = adminExport.shiftSummaries.single()
            assertEquals(seeded.third, summary.assignmentId)
            assertEquals(seeded.first, summary.vehicleId)
            assertEquals(2L, summary.vendorUserId)
            assertEquals(DriverActorCapacity.CONTRACTOR_SOLE_PROPRIETOR, summary.actorCapacity)
            assertEquals(28_800L, summary.shiftDurationSeconds)
            assertTrue(summary.sharesLocationWithCustomers)

            exportService.exportCompanyData(adminUserId = 2L, companyId = created.id).fold(
                onSuccess = { fail("expected NOT_COMPANY_ADMIN") },
                onError = { assertEquals(CompanyError.NOT_COMPANY_ADMIN, it) },
            )
            exportService.exportCompanyData(adminUserId = 1L, companyId = unrelatedCompany.id).fold(
                onSuccess = { fail("expected COMPANY_NOT_FOUND") },
                onError = { assertEquals(CompanyError.COMPANY_NOT_FOUND, it) },
            )
        }
    }
}
