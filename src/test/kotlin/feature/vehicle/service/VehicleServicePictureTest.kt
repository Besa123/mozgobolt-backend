/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.service

import com.mozgobolt.core.data.media.FakeMediaDeletionOutboxRepository
import com.mozgobolt.core.data.media.LocalDiskImageStorage
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.media.ImageSanitizationError
import com.mozgobolt.core.domain.media.ImageSanitizer
import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.media.ImageStorageUnavailableException
import com.mozgobolt.core.domain.media.SanitizedImage
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.security.VirusScanResult
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehiclePictureResult
import com.mozgobolt.feature.vehicle.domain.model.VehicleUpdate
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

class VehicleServicePictureTest {
    @Test
    fun `an admin upload stores sanitized bytes publishes the serving route and can read the picture back`() {
        runBlocking {
            val fixedNow = java.time.Instant.parse("2026-12-26T09:00:00Z")
            val fixedClock = java.time.Clock.fixed(fixedNow, java.time.ZoneOffset.UTC)
            val imageStorage = FakeImageStorage()
            val fx = VehicleServiceFixture(imageStorage = imageStorage, clock = fixedClock)
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            fx.membershipRepository.seed(companyId = 1, userId = 11, role = CompanyRole.MEMBER)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-1").fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )
            fx.syncService.recorded.clear()
            val rawBytes = byteArrayOf(9, 8, 7)

            val result =
                withTempUploadFile(rawBytes) { file ->
                    fx.service.uploadVehiclePicture(
                        adminUserId = 10,
                        companyId = 1,
                        vehicleId = vehicle.id,
                        file = file,
                    )
                }

            val updated = result.fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            assertEquals("/api/v1/vehicles/${vehicle.id}/picture", updated.pictureUrl)
            assertEquals(fixedNow, updated.photoConsentAttestedAt)
            assertEquals(10L, updated.photoConsentAttestedByUserId)
            val storageKey = requireNotNull(updated.pictureStorageKey)
            assertTrue(storageKey.startsWith("vehicles/${vehicle.id}/"))
            assertContentEquals(byteArrayOf(1), imageStorage.stored[storageKey])
            assertEquals(
                setOf(10L, 11L),
                fx.syncService.recorded
                    .filter { it.entityType == SyncEntityType.VEHICLE && it.entityId == vehicle.id }
                    .map { it.userId }
                    .toSet(),
            )

            val fetched =
                fx.service.getVehiclePictureForViewer(10L, vehicle.id).fold(
                    onSuccess = { it },
                    onError = { fail("expected stored picture but got $it") },
                )
            assertContentEquals(byteArrayOf(1), fetched.bytes)

            imageStorage.stored.clear()
            fx.service.getVehiclePictureForViewer(10L, vehicle.id).fold(
                onSuccess = { fail("expected missing stored picture but got ${it.bytes.size} bytes") },
                onError = { assertEquals(VehicleError.VEHICLE_NOT_FOUND, it) },
            )
        }
    }

    @Test
    fun `vehicle picture upload works with the default local storage key namespace`() =
        runBlocking {
            withTemporaryDirectory { directory ->
                val fx =
                    VehicleServiceFixture(
                        imageStorage = LocalDiskImageStorage(directory.toString()),
                    )
                fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
                val vehicle =
                    fx.service.createVehicle(10, 1, "Truck", "PLATE-LOCAL").fold(
                        onSuccess = { it },
                        onError = { fail("$it") },
                    )

                withTempUploadFile(byteArrayOf(9, 8, 7)) { file ->
                    fx.service.uploadVehiclePicture(10, 1, vehicle.id, file)
                }.fold(
                    onSuccess = { assertEquals("/api/v1/vehicles/${vehicle.id}/picture", it.pictureUrl) },
                    onError = { fail("expected local upload success but got $it") },
                )

                val fetched =
                    fx.service.getVehiclePictureForViewer(10L, vehicle.id).fold(
                        onSuccess = { it },
                        onError = { fail("expected stored picture but got $it") },
                    )
                assertContentEquals(byteArrayOf(1), fetched.bytes)
            }
        }

    @Test
    fun `a stored object is not served after the vehicle picture URL changes`() =
        runBlocking {
            val imageStorage = FakeImageStorage()
            val outbox = FakeMediaDeletionOutboxRepository()
            val fx = VehicleServiceFixture(imageStorage = imageStorage, mediaDeletionOutboxRepository = outbox)
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-EXTERNAL").fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )
            val uploaded =
                withTempUploadFile(byteArrayOf(9, 8, 7)) { file ->
                    fx.service.uploadVehiclePicture(10, 1, vehicle.id, file)
                }.fold(
                    onSuccess = { it },
                    onError = { fail("expected upload success but got $it") },
                )
            val uploadedKey = requireNotNull(uploaded.pictureStorageKey)
            fx.service
                .updateVehicle(
                    adminUserId = 10,
                    companyId = 1,
                    vehicleId = vehicle.id,
                    update =
                        VehicleUpdate(
                            licensePlate = PatchField.Value(vehicle.licensePlate),
                            pictureUrl = PatchField.Null,
                        ),
                    expectedVersion = uploaded.version,
                ).fold(
                    onSuccess = {},
                    onError = { fail("expected picture URL update but got $it") },
                )

            fx.service.getVehiclePictureForViewer(10L, vehicle.id).fold(
                onSuccess = { fail("expected unlinked image to be unavailable but got ${it.bytes.size} bytes") },
                onError = { assertEquals(VehicleError.VEHICLE_NOT_FOUND, it) },
            )
            assertEquals(listOf(uploadedKey), outbox.enqueuedKeys)
        }

    @Test
    fun `a picture replacement atomically switches to a new storage key and enqueues the old object`() =
        runBlocking {
            val imageStorage = FakeImageStorage()
            val outbox = FakeMediaDeletionOutboxRepository()
            val sanitizer =
                object : ImageSanitizer {
                    override suspend fun sanitize(file: Path) =
                        AppResult.Success(
                            SanitizedImage(
                                bytes = Files.readAllBytes(file),
                                width = 1,
                                height = 1,
                                contentType = "image/jpeg",
                            ),
                        )
                }
            val fx =
                VehicleServiceFixture(
                    imageSanitizer = sanitizer,
                    imageStorage = imageStorage,
                    mediaDeletionOutboxRepository = outbox,
                )
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-REPLACE").fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )

            val first =
                withTempUploadFile(byteArrayOf(1)) { file ->
                    fx.service.uploadVehiclePicture(10, 1, vehicle.id, file)
                }.fold(
                    onSuccess = { it },
                    onError = { fail("expected first upload success but got $it") },
                )
            val firstKey = requireNotNull(first.pictureStorageKey)
            val second =
                withTempUploadFile(byteArrayOf(2)) { file ->
                    fx.service.uploadVehiclePicture(10, 1, vehicle.id, file)
                }.fold(
                    onSuccess = { it },
                    onError = { fail("expected replacement upload success but got $it") },
                )
            val secondKey = requireNotNull(second.pictureStorageKey)

            assertTrue(firstKey != secondKey)
            assertEquals(listOf(firstKey), outbox.enqueuedKeys)
            assertTrue(secondKey in imageStorage.stored)
            assertContentEquals(
                byteArrayOf(2),
                fx.service.getVehiclePictureForViewer(10L, vehicle.id).fold(
                    onSuccess = { it.bytes },
                    onError = { fail("expected current picture but got $it") },
                ),
            )
        }

    @Test
    fun `omitted pictureUrl preserves the image while explicit null clears it`() =
        runBlocking {
            val imageStorage = FakeImageStorage()
            val outbox = FakeMediaDeletionOutboxRepository()
            val fx = VehicleServiceFixture(imageStorage = imageStorage, mediaDeletionOutboxRepository = outbox)
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-PATCH").fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )
            val uploaded =
                withTempUploadFile(byteArrayOf(1)) { file ->
                    fx.service.uploadVehiclePicture(10, 1, vehicle.id, file)
                }.fold(
                    onSuccess = { it },
                    onError = { fail("expected upload success but got $it") },
                )
            val storageKey = requireNotNull(uploaded.pictureStorageKey)

            val plateUpdate =
                fx.service
                    .updateVehicle(
                        adminUserId = 10,
                        companyId = 1,
                        vehicleId = vehicle.id,
                        update =
                            VehicleUpdate(
                                licensePlate = PatchField.Value("PLATE-PATCH-2"),
                                pictureUrl = PatchField.Omitted,
                            ),
                        expectedVersion = uploaded.version,
                    ).fold(
                        onSuccess = { it },
                        onError = { fail("expected plate update success but got $it") },
                    )
            assertEquals("PLATE-PATCH-2", plateUpdate.licensePlate)
            assertEquals("/api/v1/vehicles/${vehicle.id}/picture", plateUpdate.pictureUrl)
            assertEquals(storageKey, plateUpdate.pictureStorageKey)
            assertContentEquals(byteArrayOf(1), imageStorage.stored[storageKey])

            val pictureCleared =
                fx.service
                    .updateVehicle(
                        adminUserId = 10,
                        companyId = 1,
                        vehicleId = vehicle.id,
                        update =
                            VehicleUpdate(
                                licensePlate = PatchField.Omitted,
                                pictureUrl = PatchField.Null,
                            ),
                        expectedVersion = plateUpdate.version,
                    ).fold(
                        onSuccess = { it },
                        onError = { fail("expected picture clear success but got $it") },
                    )
            assertEquals("PLATE-PATCH-2", pictureCleared.licensePlate)
            assertEquals(null, pictureCleared.pictureUrl)
            assertEquals(null, pictureCleared.pictureStorageKey)
            assertEquals(listOf(storageKey), outbox.enqueuedKeys)
        }

    @Test
    fun `a non-clean virus scan rejects the upload before sanitizing or storing bytes`() {
        runBlocking {
            listOf(
                VirusScanResult.Infected("test-signature") to VehicleError.INVALID_IMAGE,
                VirusScanResult.Unavailable to VehicleError.VIRUS_SCANNER_UNAVAILABLE,
            ).forEach { (scanResult, expectedError) ->
                val imageStorage = FakeImageStorage()
                val fx =
                    VehicleServiceFixture(
                        virusScanner = FakeVirusScanner(scanResult),
                        imageStorage = imageStorage,
                    )
                fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
                val vehicle =
                    fx.service.createVehicle(10, 1, "Truck", "PLATE-1").fold(
                        onSuccess = { it },
                        onError = { fail("$it") },
                    )

                withTempUploadFile(byteArrayOf(1, 2, 3)) { file ->
                    fx.service.uploadVehiclePicture(10, 1, vehicle.id, file)
                }.fold(
                    onSuccess = { fail("expected $expectedError but got success") },
                    onError = { assertEquals(expectedError, it) },
                )

                assertTrue(imageStorage.stored.isEmpty())
            }
        }
    }

    @Test
    fun `a sanitizer rejection prevents storing the source image`() {
        runBlocking {
            val imageStorage = FakeImageStorage()
            val fx =
                VehicleServiceFixture(
                    imageSanitizer =
                        FakeImageSanitizer(
                            AppResult.Error(ImageSanitizationError.CORRUPT),
                        ),
                    imageStorage = imageStorage,
                )
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-1").fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )

            withTempUploadFile(byteArrayOf(1, 2, 3)) { file ->
                fx.service.uploadVehiclePicture(10, 1, vehicle.id, file)
            }.fold(
                onSuccess = { fail("expected INVALID_IMAGE but got success") },
                onError = { assertEquals(VehicleError.INVALID_IMAGE, it) },
            )

            assertTrue(imageStorage.stored.isEmpty())
        }
    }

    @Test
    fun `picture uploads reject callers without admin membership and missing or archived vehicles`() {
        runBlocking {
            val nonMember = VehicleServiceFixture()
            withTempUploadFile { file -> nonMember.service.uploadVehiclePicture(10, 1, 999, file) }.fold(
                onSuccess = { fail("expected NOT_A_MEMBER but got success") },
                onError = { assertEquals(VehicleError.NOT_A_MEMBER, it) },
            )

            val member = VehicleServiceFixture()
            member.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.MEMBER)
            withTempUploadFile { file -> member.service.uploadVehiclePicture(10, 1, 999, file) }.fold(
                onSuccess = { fail("expected NOT_ADMIN but got success") },
                onError = { assertEquals(VehicleError.NOT_ADMIN, it) },
            )

            val admin = VehicleServiceFixture()
            admin.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            withTempUploadFile { file -> admin.service.uploadVehiclePicture(10, 1, 999, file) }.fold(
                onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") },
                onError = { assertEquals(VehicleError.VEHICLE_NOT_FOUND, it) },
            )

            val otherCompany = VehicleServiceFixture()
            otherCompany.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            otherCompany.membershipRepository.seed(companyId = 2, userId = 20, role = CompanyRole.ADMIN)
            val foreignVehicle =
                otherCompany.service.createVehicle(20, 2, "Other truck", "PLATE-2").fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )
            withTempUploadFile { file ->
                otherCompany.service.uploadVehiclePicture(10, 1, foreignVehicle.id, file)
            }.fold(
                onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") },
                onError = { assertEquals(VehicleError.VEHICLE_NOT_FOUND, it) },
            )

            val archived = VehicleServiceFixture()
            archived.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val archivedVehicle =
                archived.service.createVehicle(10, 1, "Archived truck", "PLATE-3").fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )
            archived.service.archiveVehicle(10, 1, archivedVehicle.id).fold(
                onSuccess = {},
                onError = { fail("$it") },
            )
            withTempUploadFile { file ->
                archived.service.uploadVehiclePicture(10, 1, archivedVehicle.id, file)
            }.fold(
                onSuccess = { fail("expected VEHICLE_NOT_FOUND but got success") },
                onError = { assertEquals(VehicleError.VEHICLE_NOT_FOUND, it) },
            )
        }
    }

    private suspend fun withTemporaryDirectory(block: suspend (Path) -> Unit) {
        val directory = Files.createTempDirectory("vehicle-picture-test")
        try {
            block(directory)
        } finally {
            deleteDirectory(directory)
        }
    }

    private fun deleteDirectory(directory: Path) {
        Files.walk(directory).use { paths ->
            paths
                .sorted(Comparator.reverseOrder())
                .forEach { path -> Files.deleteIfExists(path) }
        }
    }

    @Test
    fun `uploadVehiclePicture enforces expectedVersion and cleans up unreferenced object on conflict`() =
        runBlocking {
            val imageStorage = FakeImageStorage()
            val fx = VehicleServiceFixture(imageStorage = imageStorage)
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-VER").fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )
            val uploaded =
                withTempUploadFile(byteArrayOf(1)) { file ->
                    fx.service.uploadVehiclePicture(10, 1, vehicle.id, file, expectedVersion = vehicle.version)
                }.fold(onSuccess = { it }, onError = { fail("$it") })
            val activeKey = requireNotNull(uploaded.pictureStorageKey)

            withTempUploadFile(byteArrayOf(2)) { file ->
                fx.service.uploadVehiclePicture(10, 1, vehicle.id, file, expectedVersion = vehicle.version)
            }.fold(
                onSuccess = { fail("expected PRECONDITION_FAILED") },
                onError = { assertEquals(VehicleError.PRECONDITION_FAILED, it) },
            )
            assertEquals(setOf(activeKey), imageStorage.stored.keys)
        }

    @Test
    fun `getVehiclePictureForViewer returns NotModified without reading from storage when ETag matches`() =
        runBlocking {
            var readCount = 0
            val imageStorage =
                object : ImageStorage {
                    val backing = mutableMapOf<String, ByteArray>()

                    override suspend fun store(
                        key: String,
                        bytes: ByteArray,
                    ) {
                        backing[key] = bytes
                    }

                    override suspend fun read(key: String): ByteArray? {
                        readCount++
                        return backing[key]
                    }

                    override suspend fun deleteKeys(keys: List<String>): Set<String> = emptySet()

                    override suspend fun deleteBestEffort(keys: List<String>) = Unit
                }
            val fx = VehicleServiceFixture(imageStorage = imageStorage)
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-304").fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )
            val uploaded =
                withTempUploadFile(byteArrayOf(1)) { file ->
                    fx.service.uploadVehiclePicture(10, 1, vehicle.id, file)
                }.fold(onSuccess = { it }, onError = { fail("$it") })

            val conditionalResult =
                fx.service
                    .getVehiclePictureForViewer(10L, vehicle.id) { version -> version == uploaded.version }
                    .fold(onSuccess = { it }, onError = { fail("$it") })

            assertIs<VehiclePictureResult.NotModified>(conditionalResult)
            assertEquals(uploaded.version, conditionalResult.version)
            assertEquals(0, readCount, "304 Not Modified must not read bytes from object storage")
        }

    @Test
    fun `storage outage maps to MEDIA_STORAGE_UNAVAILABLE on upload and read`() =
        runBlocking {
            val failingStorage =
                object : ImageStorage {
                    override suspend fun store(
                        key: String,
                        bytes: ByteArray,
                    ) = throw ImageStorageUnavailableException("S3 down")

                    override suspend fun read(key: String): ByteArray? =
                        throw ImageStorageUnavailableException("S3 down")

                    override suspend fun deleteKeys(keys: List<String>): Set<String> = emptySet()

                    override suspend fun deleteBestEffort(keys: List<String>) = Unit
                }
            val fx = VehicleServiceFixture(imageStorage = failingStorage)
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-503").fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )

            withTempUploadFile(byteArrayOf(1)) { file ->
                fx.service.uploadVehiclePicture(10, 1, vehicle.id, file)
            }.fold(
                onSuccess = { fail("expected MEDIA_STORAGE_UNAVAILABLE") },
                onError = { assertEquals(VehicleError.MEDIA_STORAGE_UNAVAILABLE, it) },
            )

            fx.vehicleRepository.updatePictureUrl(
                vehicleId = vehicle.id,
                pictureUrl = "/api/v1/vehicles/${vehicle.id}/picture",
                pictureStorageKey = "vehicles/${vehicle.id}/k1",
            )
            fx.service.getVehiclePictureForViewer(10L, vehicle.id).fold(
                onSuccess = { fail("expected MEDIA_STORAGE_UNAVAILABLE") },
                onError = { assertEquals(VehicleError.MEDIA_STORAGE_UNAVAILABLE, it) },
            )
        }

    @Test
    fun `upload, patch, and archive enqueue superseded or archived storage keys into deletion outbox`() =
        runBlocking {
            val outbox = FakeMediaDeletionOutboxRepository()
            val fx = VehicleServiceFixture(mediaDeletionOutboxRepository = outbox)
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-OUTBOX").fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )
            val first =
                withTempUploadFile(byteArrayOf(1)) { file ->
                    fx.service.uploadVehiclePicture(10, 1, vehicle.id, file)
                }.fold(onSuccess = { it }, onError = { fail("$it") })
            val firstKey = requireNotNull(first.pictureStorageKey)

            // Preserving the self-route via PATCH does not enqueue or clear the uploaded picture.
            val preserved =
                fx.service
                    .updateVehicle(
                        adminUserId = 10,
                        companyId = 1,
                        vehicleId = vehicle.id,
                        update = VehicleUpdate(pictureUrl = PatchField.Value("/api/v1/vehicles/${vehicle.id}/picture")),
                        expectedVersion = first.version,
                    ).fold(onSuccess = { it }, onError = { fail("$it") })
            assertEquals(firstKey, preserved.pictureStorageKey)
            assertTrue(outbox.enqueuedKeys.isEmpty())

            val second =
                withTempUploadFile(byteArrayOf(2)) { file ->
                    fx.service.uploadVehiclePicture(10, 1, vehicle.id, file)
                }.fold(onSuccess = { it }, onError = { fail("$it") })
            val secondKey = requireNotNull(second.pictureStorageKey)
            assertEquals(listOf(firstKey), outbox.enqueuedKeys)

            fx.service.archiveVehicle(10, 1, vehicle.id).fold(onSuccess = {}, onError = { fail("$it") })
            assertEquals(listOf(firstKey, secondKey), outbox.enqueuedKeys)
        }

    @Test
    fun `orphan cleanup failure during upload rollback falls back to durable outbox enqueue`() =
        runBlocking {
            val outbox = FakeMediaDeletionOutboxRepository()
            val storedKeys = mutableMapOf<String, ByteArray>()
            var onStoreHook: (suspend () -> Unit)? = null
            val deleteFailingStorage =
                object : ImageStorage {
                    override suspend fun store(
                        key: String,
                        bytes: ByteArray,
                    ) {
                        storedKeys[key] = bytes
                        onStoreHook?.invoke()
                    }

                    override suspend fun read(key: String): ByteArray? = storedKeys[key]

                    override suspend fun deleteKeys(keys: List<String>): Set<String> =
                        throw ImageStorageUnavailableException("delete failed during rollback")

                    override suspend fun deleteBestEffort(keys: List<String>) = Unit
                }
            val fx = VehicleServiceFixture(imageStorage = deleteFailingStorage, mediaDeletionOutboxRepository = outbox)
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-ORPHAN").fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )

            // Simulate a concurrent version bump occurring after precheck passed and S3 store succeeded.
            onStoreHook = {
                fx.vehicleRepository.updateDetails(
                    vehicleId = vehicle.id,
                    companyId = 1,
                    licensePlate = "PLATE-CONCURRENT",
                    pictureUrl = vehicle.pictureUrl,
                    pictureStorageKey = vehicle.pictureStorageKey,
                    expectedVersion = vehicle.version,
                )
            }

            withTempUploadFile(byteArrayOf(8)) { file ->
                fx.service.uploadVehiclePicture(10, 1, vehicle.id, file, expectedVersion = vehicle.version)
            }.fold(
                onSuccess = { fail("expected PRECONDITION_FAILED") },
                onError = { assertEquals(VehicleError.PRECONDITION_FAILED, it) },
            )

            assertEquals(1, storedKeys.size)
            assertEquals(storedKeys.keys.toList(), outbox.enqueuedKeys)
        }

    @Test
    fun `quarantined vehicle rejects picture upload without enqueuing previous key to deletion outbox`() =
        runBlocking {
            val outbox = FakeMediaDeletionOutboxRepository()
            val fx = VehicleServiceFixture(mediaDeletionOutboxRepository = outbox)
            fx.membershipRepository.seed(companyId = 1, userId = 10, role = CompanyRole.ADMIN)
            val vehicle =
                fx.service.createVehicle(10, 1, "Truck", "PLATE-Q").fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )
            val initial =
                withTempUploadFile(byteArrayOf(1, 2, 3)) { file ->
                    fx.service.uploadVehiclePicture(10, 1, vehicle.id, file)
                }.fold(onSuccess = { it }, onError = { fail("$it") })
            val previousKey = requireNotNull(initial.pictureStorageKey)

            fx.vehicleRepository.setQuarantinedAt(vehicle.id, java.time.Instant.parse("2026-12-26T10:00:00Z"))

            withTempUploadFile(byteArrayOf(4, 5, 6)) { file ->
                fx.service.uploadVehiclePicture(10, 1, vehicle.id, file)
            }.fold(
                onSuccess = { fail("expected VEHICLE_NOT_FOUND") },
                onError = { assertEquals(VehicleError.VEHICLE_NOT_FOUND, it) },
            )
            assertTrue(outbox.enqueuedKeys.isEmpty())
            assertEquals(previousKey, fx.vehicleRepository.findById(vehicle.id)?.pictureStorageKey)
        }
}
