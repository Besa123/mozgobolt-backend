/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.service

import com.mozgobolt.core.data.media.FakeMediaDeletionOutboxRepository
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehicleUpdate
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class VehicleServiceArchiveTest {
    @Test
    fun `an admin can archive a vehicle with no active session`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            fx.membershipRepository.seed(companyId = 1, userId = 11, role = CompanyRole.MEMBER)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-1").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.syncService.recorded.clear()

            val result = fx.service.archiveVehicle(adminUserId = 10, companyId = 1, vehicleId = vehicle.id)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertTrue(fx.vehicleRepository.findById(vehicle.id)!!.archivedAt != null)
            assertTrue(fx.vehicleRepository.findAllByCompany(1).isEmpty(), "archived vehicles must not be listed")
            assertEquals(0, fx.vehicleAssignmentService.endActiveAssignmentForVendorInCompanyCallCount)
            val vehicleChanges =
                fx.syncService.recorded.filter {
                    it.entityType == SyncEntityType.VEHICLE && it.entityId == vehicle.id
                }
            assertEquals(
                setOf(10L, 11L),
                vehicleChanges.map { it.userId }.toSet(),
            )
            assertTrue(fx.syncService.recorded.none { it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT })
        }
    }

    @Test
    fun `archiving a vehicle with an active session batches assignment and vehicle sync changes by user`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            fx.membershipRepository.seed(companyId = 1, userId = 11, role = CompanyRole.MEMBER)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-1").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.vehicleAssignmentService.seedActiveAssignment(
                companyId = 1,
                vehicleId = vehicle.id,
                vendorUserId = 20,
            )
            fx.syncService.recorded.clear()

            val result = fx.service.archiveVehicle(adminUserId = 10, companyId = 1, vehicleId = vehicle.id)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(1, fx.vehicleAssignmentService.endActiveAssignmentForVendorInCompanyCallCount)
            val vehicleChanges =
                fx.syncService.recorded.filter {
                    it.entityType == SyncEntityType.VEHICLE && it.entityId == vehicle.id
                }
            val assignmentChanges =
                fx.syncService.recorded.filter { it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT }
            assertEquals(setOf(10L, 11L), vehicleChanges.map { it.userId }.toSet())
            assertEquals(setOf(10L, 20L), assignmentChanges.map { it.userId }.toSet())
            assertTrue(vehicleChanges.all { it.operation == SyncOperation.UPSERT })
            assertTrue(assignmentChanges.all { it.operation == SyncOperation.UPSERT })
        }
    }

    @Test
    fun `archive aborts if an active assignment could not be ended`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-1").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.vehicleAssignmentService.seedActiveAssignment(
                companyId = 1,
                vehicleId = vehicle.id,
                vendorUserId = 20,
            )
            fx.vehicleAssignmentService.failEndingActiveAssignment()

            val result = fx.service.archiveVehicle(adminUserId = 10, companyId = 1, vehicleId = vehicle.id)

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(VehicleError.VEHICLE_NOT_FOUND, it)
            })
            assertEquals(
                2,
                fx.vehicleAssignmentService.endActiveAssignmentForVendorInCompanyCallCount,
                "archive rechecks and retries only while the assignment is still active",
            )
            assertEquals(null, fx.vehicleRepository.findById(vehicle.id)?.archivedAt)
            assertEquals(1, fx.syncService.recorded.size, "only vehicle creation should have been synced")
        }
    }

    @Test
    fun `archiving an already-archived vehicle is a clean no-op success`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-1").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service
                .archiveVehicle(adminUserId = 10, companyId = 1, vehicleId = vehicle.id)
                .fold(onSuccess = {}, onError = { fail("$it") })
            assertEquals(0, fx.vehicleAssignmentService.endActiveAssignmentForVendorInCompanyCallCount)

            val result = fx.service.archiveVehicle(adminUserId = 10, companyId = 1, vehicleId = vehicle.id)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(
                0,
                fx.vehicleAssignmentService.endActiveAssignmentForVendorInCompanyCallCount,
                "re-archiving must not attempt to end an assignment a second time",
            )
        }
    }

    @Test
    fun `a plain member cannot archive a vehicle`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.MEMBER)
            val seeded = fx.vehicleRepository.create(1, "Truck", "PLATE-1", null)!!

            val result = fx.service.archiveVehicle(adminUserId = 10, companyId = 1, vehicleId = seeded.id)

            result.fold(onSuccess = { fail("expected NOT_ADMIN but got success") }, onError = {
                assertEquals(VehicleError.NOT_ADMIN, it)
            })
        }
    }

    @Test
    fun `archiving a vehicle that belongs to a different company is rejected as not found`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            fx.membershipRepository.seed(companyId = 2, userId = 20, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service
                    .createVehicle(20, 2, "B's truck", "PLATE-B")
                    .fold(onSuccess = { it }, onError = { fail("$it") })

            val result = fx.service.archiveVehicle(adminUserId = 10, companyId = 1, vehicleId = vehicle.id)

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(VehicleError.VEHICLE_NOT_FOUND, it)
            })
        }
    }

    @Test
    fun `findVehicle treats an archived vehicle as not found`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-1").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service
                .archiveVehicle(adminUserId = 10, companyId = 1, vehicleId = vehicle.id)
                .fold(onSuccess = {}, onError = { fail("$it") })

            val result = fx.service.findVehicle(vehicle.id)

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(VehicleError.VEHICLE_NOT_FOUND, it)
            })
        }
    }

    @Test
    fun `updateVehicle rejects an archived vehicle as not found`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-1").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service
                .archiveVehicle(adminUserId = 10, companyId = 1, vehicleId = vehicle.id)
                .fold(onSuccess = {}, onError = { fail("$it") })

            val result =
                fx.service.updateVehicle(
                    adminUserId = 10,
                    companyId = 1,
                    vehicleId = vehicle.id,
                    update = VehicleUpdate(licensePlate = PatchField.Value("NEW-PLATE")),
                    expectedVersion = vehicle.version,
                )

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(VehicleError.VEHICLE_NOT_FOUND, it)
            })
        }
    }

    @Test
    fun `updateVehicle rejects a quarantined vehicle without enqueuing picture deletion`() {
        runBlocking {
            val outbox = FakeMediaDeletionOutboxRepository()
            val fx = VehicleServiceFixture(mediaDeletionOutboxRepository = outbox)
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-Q").fold(onSuccess = { it }, onError = { fail("$it") })
            val uploaded =
                withTempUploadFile(byteArrayOf(1, 2, 3)) { file ->
                    fx.service.uploadVehiclePicture(10, 1, vehicle.id, file)
                }.fold(onSuccess = { it }, onError = { fail("$it") })
            fx.vehicleRepository.setQuarantinedAt(vehicle.id, java.time.Instant.parse("2026-12-26T10:00:00Z"))

            val result =
                fx.service.updateVehicle(
                    adminUserId = 10,
                    companyId = 1,
                    vehicleId = vehicle.id,
                    update = VehicleUpdate(pictureUrl = PatchField.Null),
                    expectedVersion = uploaded.version,
                )

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND") }, onError = {
                assertEquals(VehicleError.VEHICLE_NOT_FOUND, it)
            })
            assertTrue(outbox.enqueuedKeys.isEmpty())
        }
    }

    @Test
    fun `archiving a quarantined or legally-held vehicle does not enqueue picture deletion`() {
        runBlocking {
            val outbox = FakeMediaDeletionOutboxRepository()
            val heldVehicles = mutableSetOf<Long>()
            val fx =
                VehicleServiceFixture(
                    mediaDeletionOutboxRepository = outbox,
                    legalHoldChecker =
                        object : LegalHoldChecker {
                            override suspend fun hasActiveHoldForUser(userId: Long): Boolean = false

                            override suspend fun hasActiveHoldForVehicle(vehicleId: Long): Boolean =
                                vehicleId in heldVehicles

                            override suspend fun findActiveHeldUserIds(): Set<Long> = emptySet()

                            override suspend fun hasAnyActiveHold(): Boolean = heldVehicles.isNotEmpty()
                        },
                )
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val quarantined =
                fx.service
                    .createVehicle(10, 1, "Q Truck", "PLATE-Q1")
                    .fold(onSuccess = { it }, onError = { fail("$it") })
            withTempUploadFile(byteArrayOf(1)) { file ->
                fx.service.uploadVehiclePicture(10, 1, quarantined.id, file)
            }.fold(onSuccess = { it }, onError = { fail("$it") })
            fx.vehicleRepository.setQuarantinedAt(quarantined.id, java.time.Instant.parse("2026-12-26T10:00:00Z"))

            fx.service.archiveVehicle(10, 1, quarantined.id).fold(onSuccess = {}, onError = { fail("$it") })

            val held =
                fx.service
                    .createVehicle(10, 1, "H Truck", "PLATE-H1")
                    .fold(onSuccess = { it }, onError = { fail("$it") })
            withTempUploadFile(byteArrayOf(2)) { file ->
                fx.service.uploadVehiclePicture(10, 1, held.id, file)
            }.fold(onSuccess = { it }, onError = { fail("$it") })
            heldVehicles += held.id

            fx.service.archiveVehicle(10, 1, held.id).fold(onSuccess = {}, onError = { fail("$it") })

            assertTrue(outbox.enqueuedKeys.isEmpty())
        }
    }
}
