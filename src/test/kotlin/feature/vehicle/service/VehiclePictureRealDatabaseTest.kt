/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.service

import com.mozgobolt.core.data.media.MediaDeletionOutboxRepositoryI
import com.mozgobolt.core.data.media.MediaDeletionOutboxWorker
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.media.ImageSanitizationError
import com.mozgobolt.core.domain.media.ImageSanitizer
import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.media.SanitizedImage
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.data.repository.CompanyMembershipRepositoryI
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHub
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.update
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

class VehiclePictureRealDatabaseTest {
    private class CoordinatedImageStorage : ImageStorage {
        val stored = ConcurrentHashMap<String, ByteArray>()
        val bothStoresStarted = CompletableDeferred<Unit>()
        val continueStores = CompletableDeferred<Unit>()
        private val storeCount = AtomicInteger()

        override suspend fun store(
            key: String,
            bytes: ByteArray,
        ) {
            stored[key] = bytes.copyOf()
            if (storeCount.incrementAndGet() == 2) bothStoresStarted.complete(Unit)
            continueStores.await()
        }

        override suspend fun read(key: String): ByteArray? = stored[key]?.copyOf()

        override suspend fun deleteKeys(keys: List<String>): Set<String> {
            keys.forEach(stored::remove)
            return emptySet()
        }

        override suspend fun deleteBestEffort(keys: List<String>) {
            deleteKeys(keys)
        }
    }

    private class PassThroughImageSanitizer : ImageSanitizer {
        override suspend fun sanitize(file: Path): AppResult<SanitizedImage, ImageSanitizationError> =
            AppResult.Success(
                SanitizedImage(
                    bytes = Files.readAllBytes(file),
                    width = 1,
                    height = 1,
                    contentType = "image/jpeg",
                ),
            )
    }

    private class FailingPictureSyncService : SyncService by FakeSyncService() {
        override suspend fun recordChanges(changes: List<SyncChange>) {
            error("simulated picture sync persistence failure")
        }
    }

    @Test
    fun `concurrent picture uploads keep the committed storage key and object aligned`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val (companyId, vehicleId) =
                createAdminVehicle(
                    tx = tx,
                    companyRepository = companyRepository,
                    membershipRepository = membershipRepository,
                    vehicleRepository = vehicleRepository,
                    plate = "PICTURE-PLATE",
                )
            val imageStorage = CoordinatedImageStorage()
            val service =
                createVehicleService(
                    companyRepository = companyRepository,
                    membershipRepository = membershipRepository,
                    vehicleRepository = vehicleRepository,
                    tx = tx,
                    syncService = FakeSyncService(),
                    imageStorage = imageStorage,
                    imageSanitizer = PassThroughImageSanitizer(),
                )

            val outcomes =
                coroutineScope {
                    val first =
                        async(Dispatchers.IO) {
                            withTempUploadFile(byteArrayOf(1)) { file ->
                                service.uploadVehiclePicture(1, companyId, vehicleId, file)
                            }
                        }
                    val second =
                        async(Dispatchers.IO) {
                            withTempUploadFile(byteArrayOf(2)) { file ->
                                service.uploadVehiclePicture(1, companyId, vehicleId, file)
                            }
                        }

                    try {
                        withTimeout(5_000) { imageStorage.bothStoresStarted.await() }
                    } finally {
                        imageStorage.continueStores.complete(Unit)
                    }

                    listOf(first.await(), second.await())
                }
            val uploadedKeys =
                outcomes
                    .map { outcome ->
                        requireNotNull(
                            outcome.fold(
                                onSuccess = { it.pictureStorageKey },
                                onError = { fail("expected concurrent upload success but got $it") },
                            ),
                        )
                    }.toSet()
            assertEquals(2, uploadedKeys.size)

            val persistedVehicle = requireNotNull(tx.transactional { vehicleRepository.findById(vehicleId) })
            val persistedKey = requireNotNull(persistedVehicle.pictureStorageKey)
            assertTrue(persistedKey in uploadedKeys)
            val backgroundScope = ApplicationBackgroundScope()
            try {
                MediaDeletionOutboxWorker(
                    outbox = MediaDeletionOutboxRepositoryI(),
                    imageStorage = imageStorage,
                    tx = tx,
                    backgroundScope = backgroundScope,
                ).processAvailableOnce()
            } finally {
                backgroundScope.cancelAndJoin()
            }
            assertEquals(setOf(persistedKey), imageStorage.stored.keys)
            assertContentEquals(
                imageStorage.stored[persistedKey],
                service.getVehiclePictureForViewer(1L, vehicleId).fold(
                    onSuccess = { it.bytes },
                    onError = { fail("expected committed picture but got $it") },
                ),
            )
        }
    }

    @Test
    fun `a database rollback during replacement keeps the previous picture active`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val (companyId, vehicleId) =
                createAdminVehicle(
                    tx = tx,
                    companyRepository = companyRepository,
                    membershipRepository = membershipRepository,
                    vehicleRepository = vehicleRepository,
                    plate = "PICTURE-ROLLBACK",
                )
            val imageStorage = FakeImageStorage()
            val firstUploadService =
                createVehicleService(
                    companyRepository = companyRepository,
                    membershipRepository = membershipRepository,
                    vehicleRepository = vehicleRepository,
                    tx = tx,
                    syncService = FakeSyncService(),
                    imageStorage = imageStorage,
                )
            val firstUpload =
                withTempUploadFile(byteArrayOf(1)) { file ->
                    firstUploadService.uploadVehiclePicture(1, companyId, vehicleId, file)
                }.fold(
                    onSuccess = { it },
                    onError = { fail("initial picture upload failed: $it") },
                )
            val firstStorageKey = requireNotNull(firstUpload.pictureStorageKey)
            val failingUploadService =
                createVehicleService(
                    companyRepository = companyRepository,
                    membershipRepository = membershipRepository,
                    vehicleRepository = vehicleRepository,
                    tx = tx,
                    syncService = FailingPictureSyncService(),
                    imageStorage = imageStorage,
                )

            assertFailsWith<IllegalStateException> {
                withTempUploadFile(byteArrayOf(2)) { file ->
                    failingUploadService.uploadVehiclePicture(1, companyId, vehicleId, file)
                }
            }

            val persistedVehicle = requireNotNull(tx.transactional { vehicleRepository.findById(vehicleId) })
            assertEquals(firstStorageKey, persistedVehicle.pictureStorageKey)
            assertEquals(setOf(firstStorageKey), imageStorage.stored.keys)
            assertContentEquals(
                imageStorage.stored[firstStorageKey],
                failingUploadService.getVehiclePictureForViewer(1L, vehicleId).fold(
                    onSuccess = { it.bytes },
                    onError = { fail("previous picture should remain available: $it") },
                ),
            )
        }
    }

    @Test
    fun `uploading a picture persists Ptk 2_48 consent metadata and quarantine hides picture without S3 deletion`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val outbox = MediaDeletionOutboxRepositoryI()
            val (companyId, vehicleId) =
                createAdminVehicle(
                    tx = tx,
                    companyRepository = companyRepository,
                    membershipRepository = membershipRepository,
                    vehicleRepository = vehicleRepository,
                    plate = "CONSENT-QRN",
                )
            val imageStorage = FakeImageStorage()
            val service =
                createVehicleService(
                    companyRepository = companyRepository,
                    membershipRepository = membershipRepository,
                    vehicleRepository = vehicleRepository,
                    tx = tx,
                    syncService = FakeSyncService(),
                    imageStorage = imageStorage,
                )

            val uploaded =
                withTempUploadFile(byteArrayOf(7, 8, 9)) { file ->
                    service.uploadVehiclePicture(1L, companyId, vehicleId, file)
                }.fold(onSuccess = { it }, onError = { fail("upload failed: $it") })

            val persisted = requireNotNull(tx.transactional { vehicleRepository.findById(vehicleId) })
            assertEquals(1L, persisted.photoConsentAttestedByUserId)
            assertTrue(persisted.photoConsentAttestedAt != null)
            val storageKey = requireNotNull(uploaded.pictureStorageKey)

            tx.transactional {
                VehiclesTable.update({ VehiclesTable.id eq vehicleId }) {
                    it[VehiclesTable.quarantinedAt] = Instant.now()
                    it[VehiclesTable.quarantineReasonCode] = "EKERTV_13_IP"
                }
            }

            assertEquals(
                AppResult.Error(VehicleError.VEHICLE_NOT_FOUND),
                service.getVehiclePictureForViewer(1L, vehicleId),
            )
            assertTrue(
                tx.transactional {
                    outbox.claimBatch(
                        limit = 10,
                        now = Instant.now(),
                        leaseDuration = java.time.Duration.ofSeconds(30),
                    )
                }.items.isEmpty(),
                "Quarantined picture must not enqueue S3 deletion into media_deletion_outbox",
            )
            assertTrue(storageKey in imageStorage.stored)
        }
    }

    private suspend fun createAdminVehicle(
        tx: TransactionalRunner,
        companyRepository: CompanyRepositoryI,
        membershipRepository: CompanyMembershipRepositoryI,
        vehicleRepository: VehicleRepositoryI,
        plate: String,
    ): Pair<Long, Long> =
        tx.transactional {
            val company =
                companyRepository.create(
                    name = "Vehicle picture test",
                    inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                )
            membershipRepository.addIfAbsent(company.id, 1, CompanyRole.ADMIN)
            val vehicle = checkNotNull(vehicleRepository.create(company.id, "Picture truck", plate))
            company.id to vehicle.id
        }

    private fun createVehicleService(
        companyRepository: CompanyRepositoryI,
        membershipRepository: CompanyMembershipRepositoryI,
        vehicleRepository: VehicleRepositoryI,
        tx: TransactionalRunner,
        syncService: SyncService,
        imageStorage: ImageStorage,
        imageSanitizer: ImageSanitizer = FakeImageSanitizer(),
    ) = VehicleServiceI(
        companyRepository = companyRepository,
        vehicleRepository = vehicleRepository,
        membershipRepository = membershipRepository,
        vehicleAssignmentService = FakeVehicleAssignmentService(),
        syncService = syncService,
        imageSanitizer = imageSanitizer,
        virusScanner = FakeVirusScanner(),
        imageStorage = imageStorage,
        tx = tx,
        mediaDeletionOutboxRepository = MediaDeletionOutboxRepositoryI(),
        vehicleLocationHub = NoOpVehicleLocationHub(),
    )
}
