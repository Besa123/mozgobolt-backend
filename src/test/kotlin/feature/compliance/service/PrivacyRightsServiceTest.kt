/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.service

import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.compliance.domain.PrivacyExportRepository
import com.mozgobolt.feature.compliance.domain.model.ConsentAction
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import com.mozgobolt.feature.compliance.domain.model.ConsentRecord
import com.mozgobolt.feature.compliance.domain.model.ExportedCompanyFavorite
import com.mozgobolt.feature.compliance.domain.model.ExportedCompanyMembership
import com.mozgobolt.feature.compliance.domain.model.ExportedDeviceInstallation
import com.mozgobolt.feature.compliance.domain.model.ExportedSavedLocation
import com.mozgobolt.feature.compliance.domain.model.ExportedUserProfile
import com.mozgobolt.feature.compliance.domain.model.ExportedVehicleAssignment
import com.mozgobolt.feature.compliance.domain.model.ExportedVehiclePing
import com.mozgobolt.feature.compliance.domain.model.PersonalDataExport
import com.mozgobolt.feature.compliance.domain.model.PersonalDataExportSnapshot
import com.mozgobolt.feature.compliance.domain.model.PrivacyExportScope
import com.mozgobolt.feature.compliance.domain.model.PrivacyRightsError
import com.mozgobolt.feature.compliance.domain.model.UserPolicyAcknowledgement
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.user.domain.UserPrivacyRestrictionRepository
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionStatus
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentQueryRepository
import com.mozgobolt.feature.vehicleAssignment.domain.model.ActiveVehicleAssignment
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PrivacyRightsServiceTest {
    private class FakeTransactionalRunner(
        var failBeforeCommit: Boolean = false,
    ) : TransactionalRunner {
        override suspend fun <T> transactional(block: suspend () -> T): T {
            val result = block()
            if (failBeforeCommit) error("Simulated commit failure")
            return result
        }

        override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T = block().value
    }

    private class FakePrivacyExportRepository : PrivacyExportRepository {
        val snapshotsByUserId = mutableMapOf<Long, PersonalDataExportSnapshot>()

        override suspend fun findUserPersonalData(userId: Long): PersonalDataExportSnapshot? = snapshotsByUserId[userId]
    }

    private class FakeUserPrivacyRestrictionRepository : UserPrivacyRestrictionRepository {
        val statusesByUserId = mutableMapOf<Long, ProcessingRestrictionStatus>()

        override suspend fun findProcessingRestriction(userId: Long): ProcessingRestrictionStatus? =
            statusesByUserId[userId]

        override suspend fun updateProcessingRestriction(
            userId: Long,
            state: ProcessingRestrictionState,
            reason: String?,
            restrictedAt: Instant?,
        ): Boolean {
            if (userId !in statusesByUserId) return false
            statusesByUserId[userId] = ProcessingRestrictionStatus(state, reason, restrictedAt)
            return true
        }

        override suspend fun isProcessingRestricted(userId: Long): Boolean {
            val state = statusesByUserId[userId]?.state
            return state != null && state != ProcessingRestrictionState.NONE
        }
    }

    private class FakeVehicleAssignmentQueryRepository(
        private val activeByVendor: Map<Long, VehicleAssignment> = emptyMap(),
    ) : VehicleAssignmentQueryRepository {
        override suspend fun currentDatabaseTime(): Instant = Instant.now()

        override suspend fun findActiveForVendor(vendorUserId: Long): VehicleAssignment? = activeByVendor[vendorUserId]

        override suspend fun findActiveDetailsForVendor(vendorUserId: Long): ActiveVehicleAssignment? = null

        override suspend fun findActiveForVehicle(vehicleId: Long): VehicleAssignment? = null

        override suspend fun findAllForCompany(companyId: Long): List<VehicleAssignment> = emptyList()

        override suspend fun findAllForVendor(vendorUserId: Long): List<VehicleAssignment> = emptyList()

        override suspend fun findStaleActiveBefore(
            cutoff: Instant,
            limit: Int,
        ): List<VehicleAssignment> = emptyList()
    }

    private class RecordingVehicleLocationHub : VehicleLocationHub by NoOpVehicleLocationHub() {
        val markedOfflinePairs = mutableListOf<Pair<Long, Long>>()
        val resumedAssignmentPairs = mutableListOf<Pair<Long, Long>>()

        override fun markOffline(
            vehicleId: Long,
            assignmentId: Long,
        ): Boolean {
            markedOfflinePairs += vehicleId to assignmentId
            return true
        }

        override fun resumeAssignment(
            vehicleId: Long,
            assignmentId: Long,
        ) {
            resumedAssignmentPairs += vehicleId to assignmentId
        }
    }

    private val fixedNow = Instant.parse("2026-12-26T09:00:00Z")
    private val fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC)

    private fun sampleSnapshot(userId: Long = 10L): PersonalDataExportSnapshot =
        PersonalDataExportSnapshot(
            profile =
                ExportedUserProfile(
                    id = userId,
                    email = "driver@example.com",
                    name = "Driver User",
                    role = UserRole.VENDOR,
                    emailVerified = true,
                    phoneNumber = "+36301234567",
                    phoneNumberVisible = true,
                    whatsappNumber = null,
                    whatsappVisible = false,
                    viberNumber = null,
                    viberVisible = false,
                    messengerUsername = null,
                    messengerVisible = false,
                    processingRestrictionState = ProcessingRestrictionState.NONE,
                    restrictedAt = null,
                    restrictionReason = null,
                ),
            companyMemberships =
                listOf(
                    ExportedCompanyMembership(
                        companyId = 3L,
                        role = CompanyRole.ADMIN,
                        joinedAt = fixedNow.minusSeconds(7_200),
                    ),
                ),
            savedLocations =
                listOf(
                    ExportedSavedLocation(
                        id = 21L,
                        label = "Home",
                        latitude = 47.4979,
                        longitude = 19.0402,
                        radiusKm = 2.0,
                        createdAt = fixedNow.minusSeconds(3_600),
                    ),
                ),
            companyFavorites =
                listOf(
                    ExportedCompanyFavorite(
                        companyId = 3L,
                        createdAt = fixedNow.minusSeconds(3_500),
                    ),
                ),
            vehicleAssignments =
                listOf(
                    ExportedVehicleAssignment(
                        id = 44L,
                        vehicleId = 8L,
                        companyId = 3L,
                        startedAt = fixedNow.minusSeconds(1_800),
                        endedAt = null,
                        shiftDurationSeconds = null,
                        sharesLocationWithCustomers = true,
                        actorCapacity = DriverActorCapacity.EMPLOYEE,
                    ),
                ),
            consents =
                listOf(
                    ConsentRecord(
                        id = 55L,
                        userId = userId,
                        purpose = ConsentPurpose.PROXIMITY_ALERTS,
                        action = ConsentAction.GRANTED,
                        legalDocumentVersionId = 2L,
                        uiSurface = "onboarding",
                        method = "checkbox",
                        occurredAt = fixedNow.minusSeconds(1_200),
                        expiresAt = null,
                    ),
                ),
            policyAcknowledgements =
                listOf(
                    UserPolicyAcknowledgement(
                        id = 66L,
                        userId = userId,
                        companyId = 3L,
                        actorCapacity = "EMPLOYEE",
                        legalDocumentVersionId = 4L,
                        noticeSha256 = "a".repeat(64),
                        acknowledgedAt = fixedNow.minusSeconds(1_000),
                    ),
                ),
            deviceInstallations =
                listOf(
                    ExportedDeviceInstallation(
                        id = 77L,
                        installationId = "install-user-$userId",
                        platform = DevicePlatform.ANDROID,
                        createdAt = fixedNow.minusSeconds(900),
                        updatedAt = fixedNow.minusSeconds(600),
                        registrationVersion = 2L,
                    ),
                ),
            vehiclePings =
                listOf(
                    ExportedVehiclePing(
                        vehicleId = 8L,
                        sentAt = fixedNow.minusSeconds(300),
                    ),
                ),
        )

    @Test
    fun `Art 15 access export returns full data with metadata, processors, retention windows, and enumLegend`() =
        runBlocking {
            val exportRepo =
                FakePrivacyExportRepository().apply {
                    snapshotsByUserId[10L] = sampleSnapshot(userId = 10L)
                    snapshotsByUserId[99L] = sampleSnapshot(userId = 99L)
                }
            val restrictionRepo = FakeUserPrivacyRestrictionRepository()
            val config =
                AppConfig(
                    database = AppConfig.Database(url = "jdbc:postgresql://localhost/test", user = "u", password = ""),
                    jwt = AppConfig.Jwt(issuer = "iss", audience = "aud"),
                    security = AppConfig.Security(passwordPepper = ""),
                    cors = AppConfig.Cors(),
                    email = AppConfig.Email(),
                    objectStorage = AppConfig.ObjectStorage(enabled = true),
                    push = AppConfig.Push(enabled = true),
                    retention =
                        AppConfig.Retention(
                            syncEventsRetentionDays = 45,
                            vehicleLocationsRetentionHours = 72,
                        ),
                )
            val service =
                PrivacyRightsServiceI(
                    privacyExportRepository = exportRepo,
                    userPrivacyRestrictionRepository = restrictionRepo,
                    tx = FakeTransactionalRunner(),
                    vehicleAssignmentQueryRepository = FakeVehicleAssignmentQueryRepository(),
                    vehicleLocationHub = NoOpVehicleLocationHub(),
                    syncService = FakeSyncService(),
                    clock = fixedClock,
                    metadataConfig = config.toPrivacyExportMetadataConfig(),
                )

            val result = service.exportPersonalData(userId = 10L, scope = PrivacyExportScope.ACCESS)
            val export = assertIs<AppResult.Success<PersonalDataExport>>(result).data

            assertEquals(PrivacyExportScope.ACCESS, export.scope)
            assertEquals(10L, export.profile.id)
            assertEquals(1, export.companyMemberships?.size)
            assertEquals(1, export.savedLocations.size)
            assertEquals(1, export.companyFavorites.size)
            assertEquals(1, export.vehicleAssignments.size)
            assertEquals(1, export.consents.size)
            assertEquals(1, export.policyAcknowledgements?.size)
            assertEquals(1, export.deviceInstallations?.size)
            assertEquals(1, export.vehiclePings?.size)
            assertTrue(export.consents.all { it.userId == 10L })
            assertTrue(export.policyAcknowledgements?.all { it.userId == 10L } == true)

            val metadata = assertNotNull(export.metadata)
            assertEquals(fixedNow, metadata.exportedAt)
            assertEquals("NAIH (Nemzeti Adatvédelmi és Információszabadság Hatóság)", metadata.supervisoryAuthority)
            assertEquals(45, metadata.retentionWindows.syncEventsRetentionDays)
            assertTrue(metadata.configuredProcessors.any { "PostgreSQL" in it })
            assertTrue(metadata.configuredProcessors.any { "S3" in it })
            assertTrue(metadata.configuredProcessors.any { "Firebase Cloud Messaging" in it })
            assertEquals(
                setOf("UserRole", "ProcessingRestrictionState", "ConsentAction", "DriverActorCapacity"),
                metadata.enumLegend.keys,
            )
            assertEquals(
                ProcessingRestrictionState.entries.map { it.name }.toSet(),
                metadata.enumLegend.getValue("ProcessingRestrictionState").keys,
            )
        }

    @Test
    fun `Art 20 portability export excludes metadata, companyMemberships, and policyAcknowledgements`() =
        runBlocking {
            val exportRepo =
                FakePrivacyExportRepository().apply {
                    snapshotsByUserId[10L] = sampleSnapshot(userId = 10L)
                }
            val service =
                PrivacyRightsServiceI(
                    privacyExportRepository = exportRepo,
                    userPrivacyRestrictionRepository = FakeUserPrivacyRestrictionRepository(),
                    tx = FakeTransactionalRunner(),
                    vehicleAssignmentQueryRepository = FakeVehicleAssignmentQueryRepository(),
                    vehicleLocationHub = NoOpVehicleLocationHub(),
                    syncService = FakeSyncService(),
                    clock = fixedClock,
                )

            val result = service.exportPersonalData(userId = 10L, scope = PrivacyExportScope.PORTABILITY)
            val export = assertIs<AppResult.Success<PersonalDataExport>>(result).data

            assertEquals(PrivacyExportScope.PORTABILITY, export.scope)
            assertEquals(10L, export.profile.id)
            assertEquals(1, export.savedLocations.size)
            assertEquals(1, export.companyFavorites.size)
            assertEquals(1, export.vehicleAssignments.size)
            assertEquals(1, export.consents.size)
            assertNull(export.metadata)
            assertNull(export.companyMemberships)
            assertNull(export.policyAcknowledgements)
            assertNull(export.deviceInstallations)
            assertNull(export.vehiclePings)
        }

    @Test
    fun `exportPersonalData returns USER_NOT_FOUND for unknown user`() =
        runBlocking {
            val service =
                PrivacyRightsServiceI(
                    privacyExportRepository = FakePrivacyExportRepository(),
                    userPrivacyRestrictionRepository = FakeUserPrivacyRestrictionRepository(),
                    tx = FakeTransactionalRunner(),
                    vehicleAssignmentQueryRepository = FakeVehicleAssignmentQueryRepository(),
                    vehicleLocationHub = NoOpVehicleLocationHub(),
                    syncService = FakeSyncService(),
                    clock = fixedClock,
                )

            assertEquals(
                AppResult.Error(PrivacyRightsError.USER_NOT_FOUND),
                service.exportPersonalData(userId = 404L, scope = PrivacyExportScope.ACCESS),
            )
        }

    @Test
    fun `requestRestriction validates input, updates state, records sync, and marks hub offline post-commit`() =
        runBlocking {
            val restrictionRepo =
                FakeUserPrivacyRestrictionRepository().apply {
                    statusesByUserId[10L] = ProcessingRestrictionStatus(ProcessingRestrictionState.NONE, null, null)
                }
            val activeAssignment =
                VehicleAssignment(
                    id = 44L,
                    vehicleId = 8L,
                    vendorUserId = 10L,
                    startedAt = fixedNow.minusSeconds(600),
                )
            val hub = RecordingVehicleLocationHub()
            val syncService = FakeSyncService()
            val service =
                PrivacyRightsServiceI(
                    privacyExportRepository = FakePrivacyExportRepository(),
                    userPrivacyRestrictionRepository = restrictionRepo,
                    tx = FakeTransactionalRunner(),
                    clock = fixedClock,
                    vehicleAssignmentQueryRepository =
                        FakeVehicleAssignmentQueryRepository(mapOf(10L to activeAssignment)),
                    vehicleLocationHub = hub,
                    syncService = syncService,
                )

            assertEquals(
                AppResult.Error(PrivacyRightsError.INVALID_RESTRICTION_STATE),
                service.requestRestriction(10L, ProcessingRestrictionState.NONE, "unused"),
            )
            assertEquals(
                AppResult.Error(PrivacyRightsError.INVALID_RESTRICTION_REASON),
                service.requestRestriction(10L, ProcessingRestrictionState.RESTRICTED_ACCURACY, "x".repeat(501)),
            )
            assertTrue(hub.markedOfflinePairs.isEmpty())

            val result =
                service.requestRestriction(
                    userId = 10L,
                    state = ProcessingRestrictionState.RESTRICTED_ACCURACY,
                    reason = "  Disputing phone record accuracy  ",
                )
            val status = assertIs<AppResult.Success<ProcessingRestrictionStatus>>(result).data
            assertEquals(ProcessingRestrictionState.RESTRICTED_ACCURACY, status.state)
            assertEquals("Disputing phone record accuracy", status.reason)
            assertEquals(fixedNow, status.restrictedAt)
            assertEquals(listOf(8L to 44L), hub.markedOfflinePairs)
            assertTrue(restrictionRepo.isProcessingRestricted(10L))
            assertEquals(1, syncService.recorded.size)
        }

    @Test
    fun `requestRestriction does not mark hub offline if transaction fails before commit`() =
        runBlocking {
            val restrictionRepo =
                FakeUserPrivacyRestrictionRepository().apply {
                    statusesByUserId[10L] = ProcessingRestrictionStatus(ProcessingRestrictionState.NONE, null, null)
                }
            val activeAssignment =
                VehicleAssignment(
                    id = 44L,
                    vehicleId = 8L,
                    vendorUserId = 10L,
                    startedAt = fixedNow.minusSeconds(600),
                )
            val hub = RecordingVehicleLocationHub()
            val service =
                PrivacyRightsServiceI(
                    privacyExportRepository = FakePrivacyExportRepository(),
                    userPrivacyRestrictionRepository = restrictionRepo,
                    tx = FakeTransactionalRunner(failBeforeCommit = true),
                    vehicleAssignmentQueryRepository =
                        FakeVehicleAssignmentQueryRepository(mapOf(10L to activeAssignment)),
                    vehicleLocationHub = hub,
                    syncService = FakeSyncService(),
                    clock = fixedClock,
                )

            kotlin.test.assertFailsWith<IllegalStateException> {
                service.requestRestriction(
                    userId = 10L,
                    state = ProcessingRestrictionState.RESTRICTED_LEGAL_CLAIM,
                    reason = "Pending dispute",
                )
            }
            assertTrue(hub.markedOfflinePairs.isEmpty())
        }

    @Test
    fun `liftRestriction resets restriction state back to NONE and clears reason and timestamp`() =
        runBlocking {
            val restrictionRepo =
                FakeUserPrivacyRestrictionRepository().apply {
                    statusesByUserId[10L] =
                        ProcessingRestrictionStatus(
                            state = ProcessingRestrictionState.RESTRICTED_OBJECTION_PENDING,
                            reason = "Objection filed",
                            restrictedAt = fixedNow.minusSeconds(120),
                        )
                }
            val activeAssignment =
                VehicleAssignment(
                    id = 44L,
                    vehicleId = 8L,
                    vendorUserId = 10L,
                    startedAt = fixedNow.minusSeconds(600),
                    trackingPaused = false,
                )
            val hub = RecordingVehicleLocationHub()
            val syncService = FakeSyncService()
            val service =
                PrivacyRightsServiceI(
                    privacyExportRepository = FakePrivacyExportRepository(),
                    userPrivacyRestrictionRepository = restrictionRepo,
                    tx = FakeTransactionalRunner(),
                    clock = fixedClock,
                    vehicleAssignmentQueryRepository =
                        FakeVehicleAssignmentQueryRepository(mapOf(10L to activeAssignment)),
                    vehicleLocationHub = hub,
                    syncService = syncService,
                )

            val result = service.liftRestriction(10L)
            val status = assertIs<AppResult.Success<ProcessingRestrictionStatus>>(result).data
            assertEquals(ProcessingRestrictionState.NONE, status.state)
            assertNull(status.reason)
            assertNull(status.restrictedAt)
            assertEquals(false, restrictionRepo.isProcessingRestricted(10L))
            assertEquals(1, syncService.recorded.size)
            assertEquals(listOf(8L to 44L), hub.resumedAssignmentPairs)
        }

    @Test
    fun `liftRestriction skips hub resumeAssignment when shift is paused or transaction fails`() =
        runBlocking {
            val restrictionRepo =
                FakeUserPrivacyRestrictionRepository().apply {
                    statusesByUserId[10L] =
                        ProcessingRestrictionStatus(
                            state = ProcessingRestrictionState.RESTRICTED_ACCURACY,
                            reason = "Accuracy check",
                            restrictedAt = fixedNow.minusSeconds(120),
                        )
                }
            val pausedAssignment =
                VehicleAssignment(
                    id = 44L,
                    vehicleId = 8L,
                    vendorUserId = 10L,
                    startedAt = fixedNow.minusSeconds(600),
                    trackingPaused = true,
                )
            val hub = RecordingVehicleLocationHub()
            val pausedService =
                PrivacyRightsServiceI(
                    privacyExportRepository = FakePrivacyExportRepository(),
                    userPrivacyRestrictionRepository = restrictionRepo,
                    tx = FakeTransactionalRunner(),
                    vehicleAssignmentQueryRepository =
                        FakeVehicleAssignmentQueryRepository(mapOf(10L to pausedAssignment)),
                    vehicleLocationHub = hub,
                    syncService = FakeSyncService(),
                    clock = fixedClock,
                )
            assertIs<AppResult.Success<ProcessingRestrictionStatus>>(pausedService.liftRestriction(10L))
            assertTrue(hub.resumedAssignmentPairs.isEmpty())

            val failingService =
                PrivacyRightsServiceI(
                    privacyExportRepository = FakePrivacyExportRepository(),
                    userPrivacyRestrictionRepository = restrictionRepo,
                    tx = FakeTransactionalRunner(failBeforeCommit = true),
                    vehicleAssignmentQueryRepository =
                        FakeVehicleAssignmentQueryRepository(
                            mapOf(10L to pausedAssignment.copy(trackingPaused = false)),
                        ),
                    vehicleLocationHub = hub,
                    syncService = FakeSyncService(),
                    clock = fixedClock,
                )
            kotlin.test.assertFailsWith<IllegalStateException> { failingService.liftRestriction(10L) }
            assertTrue(hub.resumedAssignmentPairs.isEmpty())
        }
}
