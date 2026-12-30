/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.service

import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.data.repository.CompanyMembershipRepositoryI
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.compliance.data.database.LegalDocumentVersionsTable
import com.mozgobolt.feature.compliance.data.repository.ComplianceRepositoryI
import com.mozgobolt.feature.compliance.domain.model.AcknowledgeTrackingNoticeCommand
import com.mozgobolt.feature.compliance.domain.model.AppendConsentRecord
import com.mozgobolt.feature.compliance.domain.model.ComplianceError
import com.mozgobolt.feature.compliance.domain.model.ConsentAction
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentType
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleAssignment.domain.TrackingNoticeComplianceChecker
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignmentError
import com.mozgobolt.feature.vehicleAssignment.service.VehicleAssignmentServiceI
import com.mozgobolt.feature.vehicleAssignment.testSessionFamilyId
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.NoOpVehicleLocationRepository
import org.jetbrains.exposed.v1.jdbc.insert
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class ComplianceRealDatabaseTest {
    @Test
    fun `tracking notice acknowledgement persists in PostgreSQL and unlocks link 428 gate`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val vehicleRepository = VehicleRepositoryI()
            val assignmentRepository = VehicleAssignmentRepositoryI()
            val complianceRepository = ComplianceRepositoryI()
            val complianceService =
                ComplianceServiceI(
                    complianceRepository = complianceRepository,
                    tx = tx,
                    companyMembershipRepository = membershipRepository,
                )
            val assignmentService =
                VehicleAssignmentServiceI(
                    vehicleAssignmentRepository = assignmentRepository,
                    companyRepository = companyRepository,
                    vehicleRepository = vehicleRepository,
                    membershipRepository = membershipRepository,
                    syncService = FakeSyncService(),
                    hub = NoOpVehicleLocationHub(),
                    tx = tx,
                    vehicleLocationRepository = NoOpVehicleLocationRepository,
                    vehicleLocationHistoryOutboxRepository = NoOpVehicleLocationHistoryOutboxRepository,
                    trackingNoticeChecker =
                        TrackingNoticeComplianceChecker { userId, companyId ->
                            complianceService.hasAcknowledgedCurrentTrackingNotice(userId, companyId)
                        },
                )

            val (companyId, vehicleId, docId) =
                tx.transactional {
                    val company =
                        companyRepository.create(
                            name = "Notice Co",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    setTenantCompanyIdInCurrentTransaction(company.id)
                    membershipRepository.addIfAbsent(company.id, 1L, CompanyRole.MEMBER)
                    val vehicle = checkNotNull(vehicleRepository.create(company.id, "Van 1", "NOT-428"))
                    val insertedDocId =
                        LegalDocumentVersionsTable.insert { row ->
                            row[docType] = LegalDocumentType.WORKPLACE_TRACKING_NOTICE
                            row[language] = "hu"
                            row[version] = "1.0"
                            row[contentSha256] = "f".repeat(64)
                            row[contentText] = "Mt. 11/A tracking notice"
                            row[effectiveAt] = Instant.now().minusSeconds(60)
                        }[LegalDocumentVersionsTable.id].value
                    Triple(company.id, vehicle.id, insertedDocId)
                }

            assertFalse(complianceService.hasAcknowledgedCurrentTrackingNotice(1L, companyId))
            assignmentService
                .link(
                    vendorUserId = 1L,
                    vehicleId = vehicleId,
                    sessionFamilyId = testSessionFamilyId(1L),
                    shareLocationWithCustomers = true,
                    expectedCurrentAssignmentId = null,
                ).fold(
                    onSuccess = { fail("expected TRACKING_NOTICE_REQUIRED before acknowledgement") },
                    onError = { assertEquals(VehicleAssignmentError.TRACKING_NOTICE_REQUIRED, it) },
                )

            val ack =
                complianceService
                    .acknowledgeTrackingNotice(
                        AcknowledgeTrackingNoticeCommand(
                            userId = 1L,
                            companyId = companyId,
                            legalDocumentVersionId = docId,
                            actorCapacity = DriverActorCapacity.CONTRACTOR_SOLE_PROPRIETOR.name,
                        ),
                    ).fold(onSuccess = { it }, onError = { fail("ack failed: $it") })
            val replayAck =
                complianceService
                    .acknowledgeTrackingNotice(
                        AcknowledgeTrackingNoticeCommand(
                            userId = 1L,
                            companyId = companyId,
                            legalDocumentVersionId = docId,
                            actorCapacity = DriverActorCapacity.CONTRACTOR_SOLE_PROPRIETOR.name,
                        ),
                    ).fold(onSuccess = { it }, onError = { fail("replay ack failed: $it") })
            assertEquals(ack.id, replayAck.id)
            assertTrue(complianceService.hasAcknowledgedCurrentTrackingNotice(1L, companyId))

            val linked =
                assignmentService
                    .link(
                        vendorUserId = 1L,
                        vehicleId = vehicleId,
                        sessionFamilyId = testSessionFamilyId(1L),
                        shareLocationWithCustomers = true,
                        expectedCurrentAssignmentId = null,
                        actorCapacity = DriverActorCapacity.CONTRACTOR_SOLE_PROPRIETOR,
                        driverContactSharingEnabled = true,
                    ).fold(onSuccess = { it }, onError = { fail("link after ack failed: $it") })
            assertEquals(DriverActorCapacity.CONTRACTOR_SOLE_PROPRIETOR, linked.actorCapacity)
            assertTrue(linked.driverContactSharingEnabled)
        }
    }

    @Test
    fun `compliance repository document consent and tracking notice status queries work end to end`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val companyRepository = CompanyRepositoryI()
            val membershipRepository = CompanyMembershipRepositoryI()
            val complianceRepository = ComplianceRepositoryI()
            val complianceService =
                ComplianceServiceI(
                    complianceRepository = complianceRepository,
                    tx = tx,
                    companyMembershipRepository = membershipRepository,
                )

            val (companyId, noticeDocId, privacyDocId) =
                tx.transactional {
                    val company =
                        companyRepository.create(
                            name = "Compliance Query Co",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    setTenantCompanyIdInCurrentTransaction(company.id)
                    membershipRepository.addIfAbsent(company.id, 1L, CompanyRole.ADMIN)
                    val noticeId =
                        LegalDocumentVersionsTable.insert { row ->
                            row[docType] = LegalDocumentType.WORKPLACE_TRACKING_NOTICE
                            row[language] = "hu"
                            row[version] = "2.0"
                            row[contentSha256] = "a".repeat(64)
                            row[contentText] = "Workplace notice v2"
                            row[effectiveAt] = Instant.now().minusSeconds(120)
                        }[LegalDocumentVersionsTable.id].value
                    val privacyId =
                        LegalDocumentVersionsTable.insert { row ->
                            row[docType] = LegalDocumentType.PRIVACY_NOTICE
                            row[language] = "en"
                            row[version] = "1.0"
                            row[contentSha256] = "b".repeat(64)
                            row[contentText] = "Privacy notice EN"
                            row[effectiveAt] = Instant.now().minusSeconds(60)
                        }[LegalDocumentVersionsTable.id].value
                    Triple(company.id, noticeId, privacyId)
                }

            val allCurrent = tx.transactional { complianceRepository.findCurrentDocuments(language = null) }
            assertTrue(allCurrent.any { it.id == noticeDocId })
            assertTrue(allCurrent.any { it.id == privacyDocId })
            val huOnly = tx.transactional { complianceRepository.findCurrentDocuments(language = " HU ") }
            assertTrue(huOnly.all { it.language == "hu" })
            val byTypeHu =
                tx.transactional {
                    complianceRepository.findCurrentDocumentsByType(LegalDocumentType.WORKPLACE_TRACKING_NOTICE, "HU")
                }
            assertEquals(listOf(noticeDocId), byTypeHu.map { it.id })
            assertNotNull(tx.transactional { complianceRepository.findDocumentById(privacyDocId) })
            assertTrue(
                tx.transactional {
                    complianceRepository.findAcknowledgementsForDocumentIds(1L, companyId, emptyList())
                }.isEmpty(),
            )

            tx.transactional {
                val now = Instant.now()
                complianceRepository.appendConsentRecord(
                    AppendConsentRecord(
                        userId = 1L,
                        purpose = ConsentPurpose.PROXIMITY_ALERTS,
                        action = ConsentAction.GRANTED,
                        legalDocumentVersionId = privacyDocId,
                        uiSurface = "settings",
                        method = "checkbox",
                        occurredAt = now.minusSeconds(10),
                        expiresAt = null,
                    ),
                )
                complianceRepository.appendConsentRecord(
                    AppendConsentRecord(
                        userId = 1L,
                        purpose = ConsentPurpose.PROXIMITY_ALERTS,
                        action = ConsentAction.WITHDRAWN,
                        legalDocumentVersionId = privacyDocId,
                        uiSurface = "settings",
                        method = "toggle",
                        occurredAt = now,
                        expiresAt = null,
                    ),
                )
            }
            val latestAll = tx.transactional { complianceRepository.findLatestConsentByUser(1L) }
            assertEquals(ConsentAction.WITHDRAWN, latestAll.single().action)
            val latestOne =
                tx.transactional {
                    complianceRepository.findLatestConsentForPurpose(1L, ConsentPurpose.PROXIMITY_ALERTS)
                }
            assertEquals(ConsentAction.WITHDRAWN, latestOne?.action)

            complianceService.getTrackingNoticeStatus(userId = 2L, companyId = companyId, language = "hu").fold(
                onSuccess = { fail("non-member should not see tracking notice status") },
                onError = { assertEquals(ComplianceError.NOT_A_MEMBER, it) },
            )
            val beforeAck =
                complianceService.getTrackingNoticeStatus(userId = 1L, companyId = companyId, language = "hu").fold(
                    onSuccess = { it },
                    onError = { fail("expected status before ack, got $it") },
                )
            assertFalse(beforeAck.acknowledged)
            assertNull(beforeAck.acknowledgedAt)

            complianceService
                .acknowledgeTrackingNotice(
                    AcknowledgeTrackingNoticeCommand(
                        userId = 1L,
                        companyId = companyId,
                        legalDocumentVersionId = noticeDocId,
                        actorCapacity = DriverActorCapacity.EMPLOYEE.name,
                    ),
                ).fold(onSuccess = {}, onError = { fail("ack failed: $it") })
            val afterAck =
                complianceService.getTrackingNoticeStatus(userId = 1L, companyId = companyId, language = "hu").fold(
                    onSuccess = { it },
                    onError = { fail("expected status after ack, got $it") },
                )
            assertTrue(afterAck.acknowledged)
            assertNotNull(afterAck.acknowledgedAt)
            assertEquals(noticeDocId, afterAck.documentVersion?.id)
        }
    }
}
