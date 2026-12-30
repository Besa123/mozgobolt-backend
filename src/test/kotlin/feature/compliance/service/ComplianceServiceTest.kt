/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.service

import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.service.FakeCompanyMembershipRepository
import com.mozgobolt.feature.compliance.domain.ComplianceRepository
import com.mozgobolt.feature.compliance.domain.model.AcknowledgeTrackingNoticeCommand
import com.mozgobolt.feature.compliance.domain.model.AppendConsentRecord
import com.mozgobolt.feature.compliance.domain.model.ComplianceError
import com.mozgobolt.feature.compliance.domain.model.ConsentAction
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import com.mozgobolt.feature.compliance.domain.model.ConsentRecord
import com.mozgobolt.feature.compliance.domain.model.InsertPolicyAcknowledgement
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentType
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentVersion
import com.mozgobolt.feature.compliance.domain.model.RecordConsentCommand
import com.mozgobolt.feature.compliance.domain.model.UserPolicyAcknowledgement
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ComplianceServiceTest {
    private class FakeTransactionalRunner : TransactionalRunner {
        override suspend fun <T> transactional(block: suspend () -> T): T = block()

        override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T = block().value
    }

    private class FakeComplianceRepository : ComplianceRepository {
        val documents = mutableListOf<LegalDocumentVersion>()
        val consentRecords = mutableListOf<ConsentRecord>()
        val acknowledgements = mutableListOf<UserPolicyAcknowledgement>()
        var lastRequestedLanguage: String? = "UNSET"
        private var nextId = 1L
        private var nextAckId = 1L

        override suspend fun findCurrentDocuments(language: String?): List<LegalDocumentVersion> {
            lastRequestedLanguage = language
            return documents.filter { doc -> language == null || doc.language == language }
        }

        override suspend fun findCurrentDocumentsByType(
            docType: LegalDocumentType,
            language: String?,
        ): List<LegalDocumentVersion> =
            documents
                .filter { doc -> doc.docType == docType && (language == null || doc.language == language) }
                .sortedWith(compareByDescending<LegalDocumentVersion> { it.effectiveAt }.thenByDescending { it.id })
                .distinctBy { it.language }

        override suspend fun findDocumentById(id: Long): LegalDocumentVersion? = documents.firstOrNull { it.id == id }

        override suspend fun findAcknowledgement(
            userId: Long,
            companyId: Long,
            legalDocumentVersionId: Long,
        ): UserPolicyAcknowledgement? =
            acknowledgements.firstOrNull {
                it.userId == userId &&
                    it.companyId == companyId &&
                    it.legalDocumentVersionId == legalDocumentVersionId
            }

        override suspend fun findAcknowledgementsForDocumentIds(
            userId: Long,
            companyId: Long,
            legalDocumentVersionIds: List<Long>,
        ): List<UserPolicyAcknowledgement> =
            acknowledgements
                .filter {
                    it.userId == userId &&
                        it.companyId == companyId &&
                        it.legalDocumentVersionId in legalDocumentVersionIds
                }.sortedByDescending { it.acknowledgedAt }

        override suspend fun insertAcknowledgementIfAbsent(
            acknowledgement: InsertPolicyAcknowledgement,
        ): UserPolicyAcknowledgement =
            findAcknowledgement(
                acknowledgement.userId,
                acknowledgement.companyId,
                acknowledgement.legalDocumentVersionId,
            ) ?: UserPolicyAcknowledgement(
                id = nextAckId++,
                userId = acknowledgement.userId,
                companyId = acknowledgement.companyId,
                actorCapacity = acknowledgement.actorCapacity,
                legalDocumentVersionId = acknowledgement.legalDocumentVersionId,
                noticeSha256 = acknowledgement.noticeSha256,
                acknowledgedAt = acknowledgement.acknowledgedAt,
            ).also(acknowledgements::add)

        override suspend fun appendConsentRecord(record: AppendConsentRecord): ConsentRecord {
            val saved =
                ConsentRecord(
                    id = nextId++,
                    userId = record.userId,
                    purpose = record.purpose,
                    action = record.action,
                    legalDocumentVersionId = record.legalDocumentVersionId,
                    uiSurface = record.uiSurface,
                    method = record.method,
                    occurredAt = record.occurredAt,
                    expiresAt = record.expiresAt,
                )
            consentRecords += saved
            return saved
        }

        override suspend fun findLatestConsentByUser(userId: Long): List<ConsentRecord> =
            consentRecords
                .filter { it.userId == userId }
                .sortedWith(compareByDescending<ConsentRecord> { it.occurredAt }.thenByDescending { it.id })
                .distinctBy { it.purpose }

        override suspend fun findLatestConsentForPurpose(
            userId: Long,
            purpose: ConsentPurpose,
        ): ConsentRecord? =
            consentRecords
                .filter { it.userId == userId && it.purpose == purpose }
                .maxWithOrNull(compareBy<ConsentRecord> { it.occurredAt }.thenBy { it.id })
    }

    private val fixedNow = Instant.parse("2026-12-25T10:00:00Z")
    private val fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC)

    private fun sampleDocument(
        id: Long = 10L,
        language: String = "hu",
    ) = LegalDocumentVersion(
        id = id,
        docType = LegalDocumentType.PRIVACY_NOTICE,
        language = language,
        version = "1.0.0",
        contentSha256 = "a".repeat(64),
        contentText = "Adatkezelési tájékoztató",
        effectiveAt = fixedNow.minusSeconds(3_600),
    )

    @Test
    fun `listCurrentDocuments normalizes language filter`() =
        runBlocking {
            val repo = FakeComplianceRepository().apply { documents += sampleDocument(language = "hu") }
            val service =
                ComplianceServiceI(
                    complianceRepository = repo,
                    tx = FakeTransactionalRunner(),
                    companyMembershipRepository = FakeCompanyMembershipRepository(),
                    clock = fixedClock,
                )

            val huDocs = service.listCurrentDocuments(" HU ")
            assertEquals(1, huDocs.size)
            assertEquals("hu", repo.lastRequestedLanguage)

            service.listCurrentDocuments("   ")
            assertEquals(null, repo.lastRequestedLanguage)
        }

    @Test
    fun `recordConsent validates document version and appends GRANTED event`() =
        runBlocking {
            val repo = FakeComplianceRepository().apply { documents += sampleDocument(id = 42L) }
            val service =
                ComplianceServiceI(
                    complianceRepository = repo,
                    tx = FakeTransactionalRunner(),
                    companyMembershipRepository = FakeCompanyMembershipRepository(),
                    clock = fixedClock,
                )

            val missing =
                service.recordConsent(
                    RecordConsentCommand(
                        userId = 7L,
                        purpose = ConsentPurpose.PROXIMITY_ALERTS,
                        legalDocumentVersionId = 999L,
                        uiSurface = "onboarding",
                        method = "checkbox",
                        expiresAt = null,
                    ),
                )
            assertEquals(AppResult.Error(ComplianceError.DOCUMENT_VERSION_NOT_FOUND), missing)
            assertTrue(repo.consentRecords.isEmpty())

            val expiresAt = fixedNow.plusSeconds(86_400)
            val granted =
                service.recordConsent(
                    RecordConsentCommand(
                        userId = 7L,
                        purpose = ConsentPurpose.PROXIMITY_ALERTS,
                        legalDocumentVersionId = 42L,
                        uiSurface = " onboarding ",
                        method = " checkbox ",
                        expiresAt = expiresAt,
                    ),
                )
            val success = (granted as AppResult.Success).data
            assertEquals(ConsentAction.GRANTED, success.action)
            assertEquals(42L, success.legalDocumentVersionId)
            assertEquals("onboarding", success.uiSurface)
            assertEquals("checkbox", success.method)
            assertEquals(fixedNow, success.occurredAt)
            assertEquals(expiresAt, success.expiresAt)
        }

    @Test
    fun `withdrawConsent requires prior consent and appends WITHDRAWN tied to prior document version`() =
        runBlocking {
            val repo = FakeComplianceRepository().apply { documents += sampleDocument(id = 42L) }
            val service =
                ComplianceServiceI(
                    complianceRepository = repo,
                    tx = FakeTransactionalRunner(),
                    companyMembershipRepository = FakeCompanyMembershipRepository(),
                    clock = fixedClock,
                )

            val neverGranted =
                service.withdrawConsent(
                    userId = 7L,
                    purpose = ConsentPurpose.OPTIONAL_ANALYTICS,
                    uiSurface = "settings",
                )
            assertEquals(AppResult.Error(ComplianceError.DOCUMENT_VERSION_NOT_FOUND), neverGranted)
            assertTrue(repo.consentRecords.isEmpty())

            service.recordConsent(
                RecordConsentCommand(
                    userId = 7L,
                    purpose = ConsentPurpose.OPTIONAL_ANALYTICS,
                    legalDocumentVersionId = 42L,
                    uiSurface = "onboarding",
                    method = "toggle",
                    expiresAt = null,
                ),
            )
            val withdrawnResult =
                service.withdrawConsent(
                    userId = 7L,
                    purpose = ConsentPurpose.OPTIONAL_ANALYTICS,
                    uiSurface = " settings ",
                )
            val withdrawn = (withdrawnResult as AppResult.Success).data
            assertEquals(ConsentAction.WITHDRAWN, withdrawn.action)
            assertEquals(42L, withdrawn.legalDocumentVersionId)
            assertEquals("settings", withdrawn.uiSurface)
            assertEquals(2, repo.consentRecords.size)
        }

    @Test
    fun `listUserConsents computes effective granted state including expiration boundary`() =
        runBlocking {
            val repo = FakeComplianceRepository().apply { documents += sampleDocument(id = 42L) }
            val service =
                ComplianceServiceI(
                    complianceRepository = repo,
                    tx = FakeTransactionalRunner(),
                    companyMembershipRepository = FakeCompanyMembershipRepository(),
                    clock = fixedClock,
                )

            repo.appendConsentRecord(
                AppendConsentRecord(
                    userId = 7L,
                    purpose = ConsentPurpose.PROXIMITY_ALERTS,
                    action = ConsentAction.GRANTED,
                    legalDocumentVersionId = 42L,
                    uiSurface = "settings",
                    method = "toggle",
                    occurredAt = fixedNow.minusSeconds(120),
                    expiresAt = fixedNow.plusSeconds(60),
                ),
            )
            repo.appendConsentRecord(
                AppendConsentRecord(
                    userId = 7L,
                    purpose = ConsentPurpose.OPTIONAL_ANALYTICS,
                    action = ConsentAction.GRANTED,
                    legalDocumentVersionId = 42L,
                    uiSurface = "settings",
                    method = "toggle",
                    occurredAt = fixedNow.minusSeconds(120),
                    expiresAt = fixedNow,
                ),
            )
            repo.appendConsentRecord(
                AppendConsentRecord(
                    userId = 7L,
                    purpose = ConsentPurpose.LIVE_MAP_SHARING,
                    action = ConsentAction.GRANTED,
                    legalDocumentVersionId = 42L,
                    uiSurface = "shift_start",
                    method = "toggle",
                    occurredAt = fixedNow.minusSeconds(120),
                    expiresAt = null,
                ),
            )
            repo.appendConsentRecord(
                AppendConsentRecord(
                    userId = 7L,
                    purpose = ConsentPurpose.LIVE_MAP_SHARING,
                    action = ConsentAction.WITHDRAWN,
                    legalDocumentVersionId = 42L,
                    uiSurface = "settings",
                    method = "explicit_withdrawal",
                    occurredAt = fixedNow.minusSeconds(10),
                    expiresAt = null,
                ),
            )

            val states = service.listUserConsents(7L).associateBy { it.purpose }
            assertTrue(states.getValue(ConsentPurpose.PROXIMITY_ALERTS).granted)
            assertFalse(states.getValue(ConsentPurpose.OPTIONAL_ANALYTICS).granted)
            assertFalse(states.getValue(ConsentPurpose.LIVE_MAP_SHARING).granted)
        }

    @Test
    fun `tracking notice gate and acknowledgement track membership, version, and sha256`() =
        runBlocking {
            val repo = FakeComplianceRepository()
            val memberships = FakeCompanyMembershipRepository()
            memberships.addIfAbsent(companyId = 5L, userId = 7L, role = CompanyRole.MEMBER)
            val service =
                ComplianceServiceI(
                    complianceRepository = repo,
                    tx = FakeTransactionalRunner(),
                    companyMembershipRepository = memberships,
                    clock = fixedClock,
                )

            // When no WORKPLACE_TRACKING_NOTICE is active yet, gate passes.
            assertTrue(service.hasAcknowledgedCurrentTrackingNotice(userId = 7L, companyId = 5L))
            val emptyStatus =
                (service.getTrackingNoticeStatus(userId = 7L, companyId = 5L) as AppResult.Success).data
            assertEquals(null, emptyStatus.documentVersion)
            assertTrue(emptyStatus.acknowledged)

            val privacyDoc = sampleDocument(id = 10L)
            val trackingNoticeV1 =
                LegalDocumentVersion(
                    id = 20L,
                    docType = LegalDocumentType.WORKPLACE_TRACKING_NOTICE,
                    language = "hu",
                    version = "1.0",
                    contentSha256 = "d".repeat(64),
                    contentText = "GPS tájékoztató",
                    effectiveAt = fixedNow.minusSeconds(60),
                )
            repo.documents += listOf(privacyDoc, trackingNoticeV1)

            assertFalse(service.hasAcknowledgedCurrentTrackingNotice(userId = 7L, companyId = 5L))
            assertEquals(
                AppResult.Error(ComplianceError.NOT_A_MEMBER),
                service.getTrackingNoticeStatus(userId = 99L, companyId = 5L),
            )
            assertEquals(
                AppResult.Error(ComplianceError.INVALID_DOCUMENT_TYPE),
                service.acknowledgeTrackingNotice(
                    AcknowledgeTrackingNoticeCommand(
                        userId = 7L,
                        companyId = 5L,
                        legalDocumentVersionId = privacyDoc.id,
                        actorCapacity = "EMPLOYEE",
                    ),
                ),
            )

            val ack =
                (
                    service.acknowledgeTrackingNotice(
                        AcknowledgeTrackingNoticeCommand(
                            userId = 7L,
                            companyId = 5L,
                            legalDocumentVersionId = trackingNoticeV1.id,
                            actorCapacity = "CONTRACTOR_SOLE_PROPRIETOR",
                        ),
                    ) as AppResult.Success
                ).data
            assertEquals(trackingNoticeV1.contentSha256, ack.noticeSha256)
            assertTrue(service.hasAcknowledgedCurrentTrackingNotice(userId = 7L, companyId = 5L))
            assertFalse(service.hasAcknowledgedCurrentTrackingNotice(userId = 7L, companyId = 6L))

            // Publishing v2 invalidates acknowledgement until v2 is acknowledged.
            repo.documents +=
                trackingNoticeV1.copy(
                    id = 21L,
                    version = "2.0",
                    contentSha256 = "e".repeat(64),
                    effectiveAt = fixedNow,
                )
            assertFalse(service.hasAcknowledgedCurrentTrackingNotice(userId = 7L, companyId = 5L))

            // Requesting an older-only language still checks acknowledgement against global latest v2.
            val enStatus =
                (
                    service.getTrackingNoticeStatus(
                        userId = 7L,
                        companyId = 5L,
                        language = "en",
                    ) as AppResult.Success
                ).data
            assertFalse(enStatus.acknowledged)
            assertEquals("2.0", enStatus.documentVersion?.version)

            // Future-effective tracking notices cannot be acknowledged before effectiveAt.
            val futureNotice =
                trackingNoticeV1.copy(
                    id = 22L,
                    version = "3.0",
                    contentSha256 = "f".repeat(64),
                    effectiveAt = fixedNow.plusSeconds(300),
                )
            repo.documents += futureNotice
            assertEquals(
                AppResult.Error(ComplianceError.INVALID_CONSENT_REQUEST),
                service.acknowledgeTrackingNotice(
                    AcknowledgeTrackingNoticeCommand(
                        userId = 7L,
                        companyId = 5L,
                        legalDocumentVersionId = futureNotice.id,
                        actorCapacity = "EMPLOYEE",
                    ),
                ),
            )
        }

    @Test
    fun `recordConsent rejects workplace tracking notice, future drafts, and non-future expiresAt`() =
        runBlocking {
            val trackingNotice =
                sampleDocument(id = 51L).copy(docType = LegalDocumentType.WORKPLACE_TRACKING_NOTICE)
            val futureDraft =
                sampleDocument(id = 52L).copy(effectiveAt = fixedNow.plusSeconds(60))
            val validDoc = sampleDocument(id = 53L)
            val repo =
                FakeComplianceRepository().apply {
                    documents += listOf(trackingNotice, futureDraft, validDoc)
                }
            val service =
                ComplianceServiceI(
                    complianceRepository = repo,
                    tx = FakeTransactionalRunner(),
                    companyMembershipRepository = FakeCompanyMembershipRepository(),
                    clock = fixedClock,
                )

            assertEquals(
                AppResult.Error(ComplianceError.INVALID_CONSENT_REQUEST),
                service.recordConsent(
                    RecordConsentCommand(
                        userId = 7L,
                        purpose = ConsentPurpose.LIVE_MAP_SHARING,
                        legalDocumentVersionId = trackingNotice.id,
                        uiSurface = "shift_start",
                        method = "checkbox",
                        expiresAt = null,
                    ),
                ),
            )
            assertEquals(
                AppResult.Error(ComplianceError.INVALID_CONSENT_REQUEST),
                service.recordConsent(
                    RecordConsentCommand(
                        userId = 7L,
                        purpose = ConsentPurpose.OPTIONAL_ANALYTICS,
                        legalDocumentVersionId = futureDraft.id,
                        uiSurface = "settings",
                        method = "toggle",
                        expiresAt = null,
                    ),
                ),
            )
            assertEquals(
                AppResult.Error(ComplianceError.INVALID_CONSENT_REQUEST),
                service.recordConsent(
                    RecordConsentCommand(
                        userId = 7L,
                        purpose = ConsentPurpose.PROXIMITY_ALERTS,
                        legalDocumentVersionId = validDoc.id,
                        uiSurface = "settings",
                        method = "toggle",
                        expiresAt = fixedNow,
                    ),
                ),
            )
            assertTrue(repo.consentRecords.isEmpty())
        }
}
