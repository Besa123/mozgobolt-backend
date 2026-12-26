/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.service

import com.mozgobolt.core.data.media.FakeMediaDeletionOutboxRepository
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.compliance.domain.UserRestrictionChecker
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehiclePictureResult
import com.mozgobolt.feature.vehicle.domain.model.VehicleUpdate
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import com.mozgobolt.feature.vehicleTracking.service.H3CellIndexer
import com.mozgobolt.feature.vehicleTracking.service.InMemoryVehicleLocationHub
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

class VehicleServiceITest {
    @Test
    fun `an admin can create a vehicle for their company`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            fx.membershipRepository.seed(companyId = 1, userId = 11, role = CompanyRole.MEMBER)
            fx.membershipRepository.seed(companyId = 2, userId = 12, role = CompanyRole.ADMIN)

            val result =
                fx.service.createVehicle(adminUserId = 10, companyId = 1, label = "Truck 1", licensePlate = "ABC-123")

            val vehicle = result.fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            assertEquals(1L, vehicle.companyId)
            assertEquals("Truck 1", vehicle.label)
            assertEquals("ABC-123", vehicle.licensePlate)
            assertEquals(null, vehicle.pictureUrl)
            assertTrue(
                fx.syncService.recorded.any { it.entityType == SyncEntityType.VEHICLE && it.entityId == vehicle.id },
            )
            assertEquals(
                setOf(10L, 11L),
                fx.syncService.recorded
                    .filter { it.entityType == SyncEntityType.VEHICLE && it.entityId == vehicle.id }
                    .map { it.userId }
                    .toSet(),
                "vehicle changes are scoped to this company's members",
            )
        }
    }

    @Test
    fun `the vehicle label is trimmed before being stored`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)

            val result =
                fx.service.createVehicle(
                    adminUserId = 10,
                    companyId = 1,
                    label = "  Truck 1  ",
                    licensePlate = "  ABC-123  ",
                )

            result.fold(
                onSuccess = { vehicle ->
                    assertEquals("Truck 1", vehicle.label)
                    assertEquals("ABC-123", vehicle.licensePlate)
                },
                onError = { fail("$it") },
            )
        }
    }

    @Test
    fun `a plain member cannot create a vehicle`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.MEMBER)

            val result =
                fx.service.createVehicle(adminUserId = 10, companyId = 1, label = "Truck 1", licensePlate = "ABC-123")

            result.fold(onSuccess = { fail("expected NOT_ADMIN but got success") }, onError = {
                assertEquals(VehicleError.NOT_ADMIN, it)
            })
            assertTrue(fx.vehicleRepository.findAllByCompany(1).isEmpty())
        }
    }

    @Test
    fun `creating a vehicle is rejected for a caller who isn't a member of the company at all`() {
        runBlocking {
            val fx = VehicleServiceFixture()

            val result =
                fx.service.createVehicle(adminUserId = 10, companyId = 1, label = "Truck 1", licensePlate = "ABC-123")

            result.fold(onSuccess = { fail("expected NOT_A_MEMBER but got success") }, onError = {
                assertEquals(VehicleError.NOT_A_MEMBER, it)
            })
            assertTrue(fx.vehicleRepository.findAllByCompany(1).isEmpty())
        }
    }

    @Test
    fun `listing vehicles is rejected for a caller who isn't a member of the company`() {
        runBlocking {
            val fx = VehicleServiceFixture()

            val result = fx.service.listCompanyVehicles(userId = 10, companyId = 1)

            result.fold(onSuccess = { fail("expected NOT_A_MEMBER but got success") }, onError = {
                assertEquals(VehicleError.NOT_A_MEMBER, it)
            })
        }
    }

    @Test
    fun `a plain member, not just an admin, can list the company's vehicles`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.MEMBER)

            val result = fx.service.listCompanyVehicles(userId = 10, companyId = 1)

            result.fold(
                onSuccess = { assertEquals(emptyList(), it.items) },
                onError = { fail("expected success but got $it") },
            )
        }
    }

    @Test
    fun `listing vehicles never leaks another company's fleet`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            fx.membershipRepository.seed(companyId = 2, userId = 20, role = CompanyRole.ADMIN)
            fx.service.createVehicle(10, 1, "A's truck", "PLATE-A").fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.createVehicle(20, 2, "B's truck", "PLATE-B").fold(onSuccess = {}, onError = { fail("$it") })

            val companyAFleet =
                fx.service
                    .listCompanyVehicles(
                        userId = 10,
                        companyId = 1,
                    ).fold(onSuccess = { it.items }, onError = { fail("$it") })

            assertEquals(listOf("A's truck"), companyAFleet.map { it.label })
        }
    }

    @Test
    fun `two vehicles can share the same label within a company`() {
        runBlocking {
            // No uniqueness invariant on label — deliberately not enforced, so this documents
            // the current, intentional behavior rather than leaving it assumed.
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)

            fx.service.createVehicle(10, 1, "Truck", "PLATE-1").fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.createVehicle(10, 1, "Truck", "PLATE-2").fold(onSuccess = {}, onError = { fail("$it") })

            val fleet = fx.service.listCompanyVehicles(10, 1).fold(onSuccess = { it.items }, onError = { fail("$it") })
            assertEquals(2, fleet.size)
        }
    }

    @Test
    fun `creating a second vehicle with a license plate already used in the same company is rejected`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            fx.service.createVehicle(10, 1, "Truck 1", "SAME-PLATE").fold(onSuccess = {}, onError = { fail("$it") })

            val result =
                fx.service.createVehicle(
                    adminUserId = 10,
                    companyId = 1,
                    label = "Truck 2",
                    licensePlate = "SAME-PLATE",
                )

            result.fold(onSuccess = { fail("expected LICENSE_PLATE_TAKEN but got success") }, onError = {
                assertEquals(VehicleError.LICENSE_PLATE_TAKEN, it)
            })
            assertEquals(1, fx.vehicleRepository.findAllByCompany(1).size)
            assertEquals(
                1,
                fx.syncService.recorded.size,
                "no sync event for a vehicle that was never actually created",
            )
        }
    }

    @Test
    fun `the same license plate is allowed across two different companies`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            fx.membershipRepository.seed(companyId = 2, userId = 20, role = CompanyRole.ADMIN)

            fx.service.createVehicle(10, 1, "A's truck", "SHARED-PLATE").fold(onSuccess = {}, onError = { fail("$it") })
            val result = fx.service.createVehicle(20, 2, "B's truck", "SHARED-PLATE")

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
        }
    }

    // --- updateVehicle() ---

    @Test
    fun `an admin can update a vehicle's plate and clear its picture`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            fx.membershipRepository.seed(companyId = 1, userId = 11, role = CompanyRole.MEMBER)
            val created =
                fx.service
                    .createVehicle(
                        10,
                        1,
                        "Truck",
                        "OLD-PLATE",
                    ).fold(onSuccess = { it }, onError = { fail("$it") })
            val vehicle =
                withTempUploadFile(byteArrayOf(1, 2, 3)) { file ->
                    fx.service.uploadVehiclePicture(10, 1, created.id, file)
                }.fold(onSuccess = { it }, onError = { fail("$it") })
            fx.syncService.recorded.clear()

            val result =
                fx.service.updateVehicle(
                    adminUserId = 10,
                    companyId = 1,
                    vehicleId = vehicle.id,
                    update =
                        VehicleUpdate(
                            licensePlate = PatchField.Value("NEW-PLATE"),
                            pictureUrl = PatchField.Null,
                        ),
                    expectedVersion = vehicle.version,
                )

            val updated = result.fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            assertEquals("NEW-PLATE", updated.licensePlate)
            assertEquals(null, updated.pictureUrl)
            assertEquals(vehicle.version + 1L, updated.version)
            assertTrue(
                fx.syncService.recorded.any { it.entityType == SyncEntityType.VEHICLE && it.entityId == vehicle.id },
            )
            assertEquals(
                listOf(10L, 11L),
                fx.syncService.recorded
                    .filter { it.entityType == SyncEntityType.VEHICLE && it.entityId == vehicle.id }
                    .map { it.userId },
            )

            fx.syncService.recorded.clear()
            fx.service
                .updateVehicle(
                    adminUserId = 10,
                    companyId = 1,
                    vehicleId = vehicle.id,
                    update = VehicleUpdate(licensePlate = PatchField.Value("STALE-PLATE")),
                    expectedVersion = vehicle.version,
                ).fold(
                    onSuccess = { fail("expected PRECONDITION_FAILED") },
                    onError = { assertEquals(VehicleError.PRECONDITION_FAILED, it) },
                )
            assertTrue(fx.syncService.recorded.isEmpty(), "stale update must not record sync changes")
        }
    }

    @Test
    fun `a plain member cannot update a vehicle`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.MEMBER)
            val seeded = fx.vehicleRepository.create(1, "Truck", "OLD-PLATE", null)!!

            val result =
                fx.service.updateVehicle(
                    adminUserId = 10,
                    companyId = 1,
                    vehicleId = seeded.id,
                    update = VehicleUpdate(licensePlate = PatchField.Value("NEW-PLATE")),
                    expectedVersion = 999L,
                )

            result.fold(onSuccess = { fail("expected NOT_ADMIN but got success") }, onError = {
                assertEquals(VehicleError.NOT_ADMIN, it)
            })
        }
    }

    @Test
    fun `updating a vehicle that doesn't exist is rejected`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)

            val result =
                fx.service.updateVehicle(
                    adminUserId = 10,
                    companyId = 1,
                    vehicleId = 999,
                    update = VehicleUpdate(licensePlate = PatchField.Value("NEW-PLATE")),
                    expectedVersion = 1L,
                )

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(VehicleError.VEHICLE_NOT_FOUND, it)
            })
        }
    }

    @Test
    fun `updating a vehicle that belongs to a different company is rejected as not found`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            fx.membershipRepository.seed(companyId = 2, userId = 20, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service
                    .createVehicle(20, 2, "B's truck", "PLATE-B")
                    .fold(onSuccess = { it }, onError = { fail("$it") })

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
    fun `updating a vehicle to a plate already used by a different vehicle in the same company is rejected`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            fx.service.createVehicle(10, 1, "Truck 1", "TAKEN-PLATE").fold(onSuccess = {}, onError = { fail("$it") })
            val vehicle2 =
                fx.service
                    .createVehicle(10, 1, "Truck 2", "OWN-PLATE")
                    .fold(onSuccess = { it }, onError = { fail("$it") })

            val result =
                fx.service.updateVehicle(
                    adminUserId = 10,
                    companyId = 1,
                    vehicleId = vehicle2.id,
                    update = VehicleUpdate(licensePlate = PatchField.Value("TAKEN-PLATE")),
                    expectedVersion = vehicle2.version,
                )

            result.fold(onSuccess = { fail("expected LICENSE_PLATE_TAKEN but got success") }, onError = {
                assertEquals(VehicleError.LICENSE_PLATE_TAKEN, it)
            })
        }
    }

    @Test
    fun `updating a vehicle to keep its own current plate is allowed`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service
                    .createVehicle(10, 1, "Truck", "SAME-PLATE")
                    .fold(onSuccess = { it }, onError = { fail("$it") })

            val result =
                fx.service.updateVehicle(
                    adminUserId = 10,
                    companyId = 1,
                    vehicleId = vehicle.id,
                    update = VehicleUpdate(licensePlate = PatchField.Value("SAME-PLATE")),
                    expectedVersion = vehicle.version,
                )

            result.fold(
                onSuccess = { assertEquals("SAME-PLATE", it.licensePlate) },
                onError = { fail("expected success but got $it") },
            )
        }
    }

    @Test
    fun `external pictureUrl is rejected on createVehicle and updateVehicle`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)

            val createResult =
                fx.service.createVehicle(10, 1, "Truck", "EXT-1", "https://example.com/truck.png")
            assertEquals(AppResult.Error(VehicleError.INVALID_IMAGE), createResult)

            val vehicle =
                fx.service
                    .createVehicle(10, 1, "Truck", "EXT-2")
                    .fold(onSuccess = { it }, onError = { fail("$it") })
            val patchResult =
                fx.service.updateVehicle(
                    adminUserId = 10,
                    companyId = 1,
                    vehicleId = vehicle.id,
                    update = VehicleUpdate(pictureUrl = PatchField.Value("https://example.com/new.png")),
                    expectedVersion = vehicle.version,
                )
            assertEquals(AppResult.Error(VehicleError.INVALID_IMAGE), patchResult)
        }
    }

    @Test
    fun `omitting licensePlate updates only pictureUrl and empty patch short-circuits without bumping version`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val created =
                fx.service
                    .createVehicle(10, 1, "Truck", "KEEP-PLATE")
                    .fold(onSuccess = { it }, onError = { fail("$it") })
            val vehicle =
                withTempUploadFile(byteArrayOf(1, 2, 3)) { file ->
                    fx.service.uploadVehiclePicture(10, 1, created.id, file)
                }.fold(onSuccess = { it }, onError = { fail("$it") })
            fx.syncService.recorded.clear()

            val noOp =
                fx.service
                    .updateVehicle(
                        adminUserId = 10,
                        companyId = 1,
                        vehicleId = vehicle.id,
                        update = VehicleUpdate(),
                        expectedVersion = vehicle.version,
                    ).fold(onSuccess = { it }, onError = { fail("$it") })
            assertEquals(vehicle, noOp)
            assertTrue(fx.syncService.recorded.isEmpty())

            val preservedSelfRoute =
                fx.service
                    .updateVehicle(
                        adminUserId = 10,
                        companyId = 1,
                        vehicleId = vehicle.id,
                        update =
                            VehicleUpdate(
                                pictureUrl = PatchField.Value("/api/v1/vehicles/${vehicle.id}/picture"),
                            ),
                        expectedVersion = noOp.version,
                    ).fold(onSuccess = { it }, onError = { fail("$it") })
            assertEquals("/api/v1/vehicles/${vehicle.id}/picture", preservedSelfRoute.pictureUrl)
            assertEquals(noOp.version, preservedSelfRoute.version)

            val clearedPicture =
                fx.service
                    .updateVehicle(
                        adminUserId = 10,
                        companyId = 1,
                        vehicleId = vehicle.id,
                        update = VehicleUpdate(pictureUrl = PatchField.Null),
                        expectedVersion = preservedSelfRoute.version,
                    ).fold(onSuccess = { it }, onError = { fail("$it") })
            assertEquals("KEEP-PLATE", clearedPicture.licensePlate)
            assertEquals(null, clearedPicture.pictureUrl)
            assertEquals(preservedSelfRoute.version + 1L, clearedPicture.version)
        }
    }

    @Test
    fun `null blank or overlong licensePlate is rejected with INVALID_LICENSE_PLATE`() {
        runBlocking {
            val fx = VehicleServiceFixture()
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service
                    .createVehicle(10, 1, "Truck", "VALID-1")
                    .fold(onSuccess = { it }, onError = { fail("$it") })

            val invalidPlates =
                listOf(
                    PatchField.Null,
                    PatchField.Value("   "),
                    PatchField.Value("A".repeat(21)),
                )
            for (plate in invalidPlates) {
                val result =
                    fx.service.updateVehicle(
                        adminUserId = 10,
                        companyId = 1,
                        vehicleId = vehicle.id,
                        update = VehicleUpdate(licensePlate = plate),
                        expectedVersion = vehicle.version,
                    )
                result.fold(
                    onSuccess = { fail("expected INVALID_LICENSE_PLATE for $plate") },
                    onError = { assertEquals(VehicleError.INVALID_LICENSE_PLATE, it) },
                )
            }
        }
    }

    // --- findVehicle() ---

    @Test
    fun `findVehicle returns a vehicle regardless of the caller's company membership`() {
        runBlocking {
            // No membership seeded at all — findVehicle is deliberately not membership-gated,
            // unlike listCompanyVehicles, since any authenticated buyer needs to look up a
            // vehicle they see on the public live map.
            val fx = VehicleServiceFixture()
            val seeded = fx.vehicleRepository.create(1, "Truck", "PLATE-1", "https://example.com/truck.png")!!

            val result = fx.service.findVehicle(seeded.id)

            result.fold(
                onSuccess = { vehicle ->
                    assertEquals(seeded.id, vehicle.id)
                    assertEquals("PLATE-1", vehicle.licensePlate)
                    assertEquals("https://example.com/truck.png", vehicle.pictureUrl)
                },
                onError = { fail("expected success but got $it") },
            )
        }
    }

    @Test
    fun `findVehicle for an unknown id is rejected as not found`() {
        runBlocking {
            val fx = VehicleServiceFixture()

            val result = fx.service.findVehicle(999)

            result.fold(onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") }, onError = {
                assertEquals(VehicleError.VEHICLE_NOT_FOUND, it)
            })
        }
    }

    @Test
    fun `findVehicleForViewer restricts numeric lookup strictly to same-company members even when live`() {
        runBlocking {
            val now = Instant.now()
            val hub = InMemoryVehicleLocationHub(H3CellIndexer())
            val fx = VehicleServiceFixture(vehicleLocationHub = hub)
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.MEMBER)
            fx.membershipRepository.seed(companyId = 2, userId = 20, role = CompanyRole.MEMBER)
            val vehicle = fx.vehicleRepository.create(1, "Truck", "PLATE-1", null)!!
            fx.vehicleAssignmentService.seedActiveAssignment(
                companyId = 1,
                vehicleId = vehicle.id,
                vendorUserId = 10,
                sharesLocationWithCustomers = true,
            )
            hub.publish(
                VehicleLocationUpdate(
                    vehicleId = vehicle.id,
                    vendorUserId = 10L,
                    latitude = 47.4979,
                    longitude = 19.0402,
                    recordedAt = now,
                    receivedAt = now,
                    cellId = H3CellIndexer().cellFor(47.4979, 19.0402),
                    assignmentId = 1L,
                    sharesLocationWithCustomers = true,
                ),
            )

            assertIs<AppResult.Success<*>>(fx.service.findVehicleForViewer(viewerUserId = 10L, vehicleId = vehicle.id))
            assertEquals(
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND),
                fx.service.findVehicleForViewer(viewerUserId = 20L, vehicleId = vehicle.id),
            )
            assertEquals(
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND),
                fx.service.findVehicleForViewer(viewerUserId = 999L, vehicleId = vehicle.id),
            )
        }
    }

    @Test
    fun `findLiveVehicleByAlias and getLiveVehiclePictureByAlias resolve live unpaused vehicles across 900s windows`() {
        runBlocking {
            val fixedNow = Instant.parse("2026-12-25T10:15:00Z")
            val hub = InMemoryVehicleLocationHub(H3CellIndexer(), clock = Clock.fixed(fixedNow, ZoneOffset.UTC))
            val imageStorage = FakeImageStorage()
            val fx = VehicleServiceFixture(vehicleLocationHub = hub, imageStorage = imageStorage)
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val created = fx.vehicleRepository.create(1, "Live Van", "SECRET-PLATE", null)!!
            val pictureBytes = byteArrayOf(1, 2, 3)
            val uploaded =
                withTempUploadFile(pictureBytes) { file ->
                    fx.service.uploadVehiclePicture(10L, 1L, created.id, file)
                }.fold(onSuccess = { it }, onError = { fail("$it") })
            fx.vehicleAssignmentService.seedActiveAssignment(
                companyId = 1,
                vehicleId = uploaded.id,
                vendorUserId = 10L,
                sharesLocationWithCustomers = true,
                trackingPaused = false,
            )
            hub.publish(
                VehicleLocationUpdate(
                    vehicleId = uploaded.id,
                    vendorUserId = 10L,
                    latitude = 47.4979,
                    longitude = 19.0402,
                    recordedAt = fixedNow,
                    receivedAt = fixedNow,
                    cellId = H3CellIndexer().cellFor(47.4979, 19.0402),
                    assignmentId = 1L,
                    sharesLocationWithCustomers = true,
                ),
            )
            val codec = LiveVehicleAliasCodec.ephemeralFallback()
            val currentAlias = codec.encode(uploaded.id, 1L, fixedNow)
            val previousAlias = codec.encode(uploaded.id, 1L, fixedNow.minusSeconds(900))

            val live =
                fx.service.findLiveVehicleByAlias(currentAlias, codec).fold(
                    onSuccess = { it },
                    onError = { fail("expected live vehicle: $it") },
                )
            assertEquals("Company 1", live.companyName)
            assertEquals(uploaded.id, live.vehicle.id)
            assertIs<AppResult.Success<*>>(fx.service.findLiveVehicleByAlias(previousAlias, codec))

            val pic =
                fx.service.getLiveVehiclePictureByAlias(currentAlias, codec).fold(
                    onSuccess = { it as VehiclePictureResult.Content },
                    onError = { fail("expected live picture: $it") },
                )
            assertContentEquals(byteArrayOf(1), pic.picture.bytes)

            // Paused assignment rejects alias lookup even if hub entry were present
            fx.vehicleAssignmentService.seedActiveAssignment(
                companyId = 1,
                vehicleId = uploaded.id,
                vendorUserId = 10L,
                sharesLocationWithCustomers = true,
                trackingPaused = true,
            )
            assertEquals(
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND),
                fx.service.findLiveVehicleByAlias(currentAlias, codec),
            )
            assertEquals(
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND),
                fx.service.getLiveVehiclePictureByAlias(currentAlias, codec),
            )
        }
    }

    @Test
    fun `findLiveVehicleByAlias returns VEHICLE_NOT_FOUND when active driver has GDPR Art 18 restriction`() {
        runBlocking {
            val fixedNow = Instant.parse("2026-12-25T10:15:00Z")
            val hub = InMemoryVehicleLocationHub(H3CellIndexer(), clock = Clock.fixed(fixedNow, ZoneOffset.UTC))
            val fx =
                VehicleServiceFixture(
                    vehicleLocationHub = hub,
                    userRestrictionChecker = UserRestrictionChecker { userId -> userId == 10L },
                )
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val created = fx.vehicleRepository.create(1, "Restricted Van", "RES-001", null)!!
            fx.vehicleAssignmentService.seedActiveAssignment(
                companyId = 1,
                vehicleId = created.id,
                vendorUserId = 10L,
                sharesLocationWithCustomers = true,
                trackingPaused = false,
            )
            hub.publish(
                VehicleLocationUpdate(
                    vehicleId = created.id,
                    vendorUserId = 10L,
                    latitude = 47.4979,
                    longitude = 19.0402,
                    recordedAt = fixedNow,
                    receivedAt = fixedNow,
                    cellId = H3CellIndexer().cellFor(47.4979, 19.0402),
                    assignmentId = 1L,
                    sharesLocationWithCustomers = true,
                ),
            )
            val codec = LiveVehicleAliasCodec.ephemeralFallback()
            val alias = codec.encode(created.id, 1L, fixedNow)

            assertEquals(
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND),
                fx.service.findLiveVehicleByAlias(alias, codec),
            )
        }
    }

    @Test
    fun `quarantined vehicle hides live alias and picture without enqueuing S3 deletion and restores cleanly`() {
        runBlocking {
            val fixedNow = Instant.parse("2026-12-25T10:15:00Z")
            val hub = InMemoryVehicleLocationHub(H3CellIndexer(), clock = Clock.fixed(fixedNow, ZoneOffset.UTC))
            val outbox = FakeMediaDeletionOutboxRepository()
            val fx = VehicleServiceFixture(vehicleLocationHub = hub, mediaDeletionOutboxRepository = outbox)
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val created = fx.vehicleRepository.create(1, "Quarantined Van", "QRN-001", null)!!
            val uploaded =
                withTempUploadFile(byteArrayOf(4, 5, 6)) { file ->
                    fx.service.uploadVehiclePicture(10L, 1L, created.id, file)
                }.fold(onSuccess = { it }, onError = { fail("$it") })
            fx.vehicleAssignmentService.seedActiveAssignment(
                companyId = 1,
                vehicleId = uploaded.id,
                vendorUserId = 10L,
                sharesLocationWithCustomers = true,
                trackingPaused = false,
            )
            hub.publish(
                VehicleLocationUpdate(
                    vehicleId = uploaded.id,
                    vendorUserId = 10L,
                    latitude = 47.4979,
                    longitude = 19.0402,
                    recordedAt = fixedNow,
                    receivedAt = fixedNow,
                    cellId = H3CellIndexer().cellFor(47.4979, 19.0402),
                    assignmentId = 1L,
                    sharesLocationWithCustomers = true,
                ),
            )
            val codec = LiveVehicleAliasCodec.ephemeralFallback()
            val alias = codec.encode(uploaded.id, 1L, fixedNow)

            fx.vehicleRepository.setQuarantinedAt(uploaded.id, fixedNow)

            assertEquals(
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND),
                fx.service.findLiveVehicleByAlias(alias, codec),
            )
            assertEquals(
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND),
                fx.service.getLiveVehiclePictureByAlias(alias, codec),
            )
            assertEquals(
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND),
                fx.service.getVehiclePictureForViewer(10L, uploaded.id),
            )
            assertEquals(
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND),
                fx.service.findVehicle(uploaded.id),
            )
            assertTrue(
                outbox.enqueuedKeys.isEmpty(),
                "Quarantining must NOT enqueue S3 deletion so bytes remain restorable",
            )

            // Restoring makes the vehicle and picture immediately available again.
            fx.vehicleRepository.setQuarantinedAt(uploaded.id, null)
            assertIs<AppResult.Success<*>>(fx.service.findLiveVehicleByAlias(alias, codec))
            assertIs<AppResult.Success<*>>(fx.service.getLiveVehiclePictureByAlias(alias, codec))
            assertIs<AppResult.Success<*>>(fx.service.getVehiclePictureForViewer(10L, uploaded.id))
        }
    }
}
