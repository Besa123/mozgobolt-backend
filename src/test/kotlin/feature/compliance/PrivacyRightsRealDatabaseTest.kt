/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance

import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.data.repository.CompanyMembershipRepositoryI
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.companyFavorite.data.repository.CompanyFavoriteRepositoryI
import com.mozgobolt.feature.compliance.data.database.LegalDocumentVersionsTable
import com.mozgobolt.feature.compliance.data.repository.ComplianceRepositoryI
import com.mozgobolt.feature.compliance.data.repository.PrivacyExportRepositoryI
import com.mozgobolt.feature.compliance.domain.model.AppendConsentRecord
import com.mozgobolt.feature.compliance.domain.model.ConsentAction
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import com.mozgobolt.feature.compliance.domain.model.InsertPolicyAcknowledgement
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentType
import com.mozgobolt.feature.compliance.domain.model.PersonalDataExport
import com.mozgobolt.feature.compliance.domain.model.PrivacyExportScope
import com.mozgobolt.feature.compliance.service.PrivacyRightsServiceI
import com.mozgobolt.feature.deviceInstallation.data.repository.DeviceInstallationRepositoryI
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.savedLocation.data.repository.SavedLocationRepositoryI
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.user.data.repository.UserPrivacyRestrictionRepositoryI
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehiclePing.data.repository.VehiclePingRepositoryI
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHub
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PrivacyRightsRealDatabaseTest {
    @Test
    fun `V5 check constraint, Art 18 restriction update and lift, and Art 15 export isolate per-user data`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val userRepo = UserRepositoryI()
            val restrictionRepo = UserPrivacyRestrictionRepositoryI()
            val exportRepo = PrivacyExportRepositoryI()
            val companyRepo = CompanyRepositoryI()
            val membershipRepo = CompanyMembershipRepositoryI()
            val vehicleRepo = VehicleRepositoryI()
            val assignmentRepo = VehicleAssignmentRepositoryI()
            val savedLocationRepo = SavedLocationRepositoryI()
            val favoriteRepo = CompanyFavoriteRepositoryI()
            val complianceRepo = ComplianceRepositoryI()
            val deviceRepo = DeviceInstallationRepositoryI(installationHashKey = UUID.randomUUID().toString())
            val pingRepo = VehiclePingRepositoryI()

            val subjectPasswordHash = "bcrypt-secret-${UUID.randomUUID()}"
            val otherPasswordHash = "bcrypt-other-${UUID.randomUUID()}"
            val subjectInstallOne = "subject-device-one-${UUID.randomUUID()}"
            val subjectInstallTwo = "subject-device-two-${UUID.randomUUID()}"
            val otherInstall = "other-secret-device-${UUID.randomUUID()}"

            val (subjectId, otherId, companyId) =
                tx.transactional {
                    val subject =
                        checkNotNull(
                            userRepo.createUser(
                                email = "subject@example.com",
                                password = subjectPasswordHash,
                                name = "Subject Driver",
                                role = UserRole.VENDOR,
                            ),
                        )
                    val other =
                        checkNotNull(
                            userRepo.createUser(
                                email = "other@example.com",
                                password = otherPasswordHash,
                                name = "Other User",
                                role = UserRole.VENDOR,
                            ),
                        )
                    val company =
                        companyRepo.create(
                            name = "Export Co",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    setTenantCompanyIdInCurrentTransaction(company.id)
                    membershipRepo.addIfAbsent(company.id, subject.id, CompanyRole.ADMIN)
                    membershipRepo.addIfAbsent(company.id, other.id, CompanyRole.MEMBER)
                    val subjectVehicle = checkNotNull(vehicleRepo.create(company.id, "Van 1", "EXP-001"))
                    val otherVehicle = checkNotNull(vehicleRepo.create(company.id, "Van 2", "EXP-002"))
                    val now = Instant.now().minusSeconds(300)
                    assignmentRepo.startAssignment(
                        vehicleId = subjectVehicle.id,
                        vendorUserId = subject.id,
                        startedAt = now,
                        locationSharingConsentedAt = now,
                        sessionFamilyId = "fam-1",
                        actorCapacity = DriverActorCapacity.EMPLOYEE,
                        isDriverContactSharingEnabled = false,
                    )
                    assignmentRepo.startAssignment(
                        vehicleId = otherVehicle.id,
                        vendorUserId = other.id,
                        startedAt = now,
                        locationSharingConsentedAt = now,
                        sessionFamilyId = "fam-2",
                        actorCapacity = DriverActorCapacity.CONTRACTOR_SOLE_PROPRIETOR,
                        isDriverContactSharingEnabled = false,
                    )
                    savedLocationRepo.create(subject.id, "Subject Home", 47.5, 19.0, 2.0)
                    savedLocationRepo.create(other.id, "Other Secret Home", 47.6, 19.1, 3.0)
                    favoriteRepo.addIfAbsent(subject.id, company.id)
                    favoriteRepo.addIfAbsent(other.id, company.id)

                    val docId =
                        LegalDocumentVersionsTable.insert { row ->
                            row[docType] = LegalDocumentType.WORKPLACE_TRACKING_NOTICE
                            row[language] = "hu"
                            row[version] = "1.0"
                            row[contentSha256] = "a".repeat(64)
                            row[contentText] = "Notice"
                            row[effectiveAt] = now
                        }[LegalDocumentVersionsTable.id].value

                    complianceRepo.appendConsentRecord(
                        AppendConsentRecord(
                            userId = subject.id,
                            purpose = ConsentPurpose.PROXIMITY_ALERTS,
                            action = ConsentAction.GRANTED,
                            legalDocumentVersionId = docId,
                            uiSurface = "settings",
                            method = "toggle",
                            occurredAt = now,
                            expiresAt = null,
                        ),
                    )
                    complianceRepo.appendConsentRecord(
                        AppendConsentRecord(
                            userId = other.id,
                            purpose = ConsentPurpose.OPTIONAL_ANALYTICS,
                            action = ConsentAction.GRANTED,
                            legalDocumentVersionId = docId,
                            uiSurface = "settings",
                            method = "toggle",
                            occurredAt = now,
                            expiresAt = null,
                        ),
                    )
                    complianceRepo.insertAcknowledgementIfAbsent(
                        InsertPolicyAcknowledgement(
                            userId = subject.id,
                            companyId = company.id,
                            actorCapacity = "EMPLOYEE",
                            legalDocumentVersionId = docId,
                            noticeSha256 = "a".repeat(64),
                            acknowledgedAt = now,
                        ),
                    )
                    complianceRepo.insertAcknowledgementIfAbsent(
                        InsertPolicyAcknowledgement(
                            userId = other.id,
                            companyId = company.id,
                            actorCapacity = "CONTRACTOR_SOLE_PROPRIETOR",
                            legalDocumentVersionId = docId,
                            noticeSha256 = "a".repeat(64),
                            acknowledgedAt = now,
                        ),
                    )
                    deviceRepo.register(subject.id, subjectInstallOne, DevicePlatform.ANDROID, now)
                    deviceRepo.register(subject.id, subjectInstallTwo, DevicePlatform.IOS, now.plusSeconds(10))
                    deviceRepo.register(other.id, otherInstall, DevicePlatform.ANDROID, now.plusSeconds(20))
                    pingRepo.recordLatest(otherVehicle.id, subject.id, now.plusSeconds(5))
                    pingRepo.recordLatest(subjectVehicle.id, subject.id, now.plusSeconds(15))
                    pingRepo.recordLatest(otherVehicle.id, other.id, now.plusSeconds(25))
                    Triple(subject.id, other.id, company.id)
                }

            val service =
                PrivacyRightsServiceI(
                    privacyExportRepository = exportRepo,
                    userPrivacyRestrictionRepository = restrictionRepo,
                    tx = tx,
                    vehicleAssignmentQueryRepository = assignmentRepo,
                    vehicleLocationHub = NoOpVehicleLocationHub(),
                    syncService = FakeSyncService(),
                )

            // Apply Art. 18 restriction and verify persistence + User.processingRestrictionState
            val restricted =
                assertIs<AppResult.Success<*>>(
                    service.requestRestriction(
                        userId = subjectId,
                        state = ProcessingRestrictionState.RESTRICTED_ACCURACY,
                        reason = "Accuracy dispute",
                    ),
                )
            assertNotNull(restricted)
            assertEquals(
                ProcessingRestrictionState.RESTRICTED_ACCURACY,
                tx.transactional { userRepo.findUserById(subjectId)?.processingRestrictionState },
            )
            assertTrue(tx.transactional { restrictionRepo.isProcessingRestricted(subjectId) })

            // Art. 15 export returns ONLY subjectId's data, zero third-party PII, zero passwordHash
            val accessResult =
                assertIs<AppResult.Success<PersonalDataExport>>(
                    service.exportPersonalData(subjectId, PrivacyExportScope.ACCESS),
                ).data
            assertEquals(subjectId, accessResult.profile.id)
            assertEquals(
                ProcessingRestrictionState.RESTRICTED_ACCURACY,
                accessResult.profile.processingRestrictionState,
            )
            assertEquals(listOf("Subject Home"), accessResult.savedLocations.map { it.label })
            assertEquals(1, accessResult.companyMemberships?.size)
            assertEquals(companyId, accessResult.companyMemberships?.single()?.companyId)
            assertEquals(1, accessResult.vehicleAssignments.size)
            assertEquals(listOf(subjectId), accessResult.consents.map { it.userId })
            assertEquals(listOf(subjectId), accessResult.policyAcknowledgements?.map { it.userId })
            assertEquals(
                listOf(subjectInstallOne, subjectInstallTwo),
                accessResult.deviceInstallations?.map { it.installationId },
            )
            assertEquals(
                accessResult.deviceInstallations?.map { it.id }?.sorted(),
                accessResult.deviceInstallations?.map { it.id },
            )
            assertEquals(2, accessResult.vehiclePings?.size)
            assertEquals(
                accessResult.vehiclePings?.map { it.sentAt }?.sorted(),
                accessResult.vehiclePings?.map { it.sentAt },
            )
            assertTrue(otherId != subjectId)
            assertTrue(subjectPasswordHash !in accessResult.toString())
            assertTrue(otherPasswordHash !in accessResult.toString())
            assertTrue("Other Secret Home" !in accessResult.toString())
            assertTrue(otherInstall !in accessResult.toString())

            val portabilityResult =
                assertIs<AppResult.Success<PersonalDataExport>>(
                    service.exportPersonalData(subjectId, PrivacyExportScope.PORTABILITY),
                ).data
            assertNull(portabilityResult.deviceInstallations)
            assertNull(portabilityResult.vehiclePings)

            // Lift back to NONE
            service.liftRestriction(subjectId)
            val liftedState = tx.transactional { restrictionRepo.findProcessingRestriction(subjectId) }
            assertEquals(ProcessingRestrictionState.NONE, liftedState?.state)
            assertNull(liftedState?.reason)
            assertNull(liftedState?.restrictedAt)

            // V5 check constraint rejects arbitrary state values
            val checkFailure =
                assertFails {
                    tx.transactional {
                        TransactionManager.current().exec(
                            stmt =
                                "UPDATE users SET processing_restriction_state = 'INVALID_STATE' WHERE id = $subjectId",
                            explicitStatementType = StatementType.UPDATE,
                        )
                    }
                }
            assertTrue(
                generateSequence<Throwable>(checkFailure) { it.cause }
                    .filterIsInstance<SQLException>()
                    .any { it.sqlState == "23514" },
            )
        }
    }
}
