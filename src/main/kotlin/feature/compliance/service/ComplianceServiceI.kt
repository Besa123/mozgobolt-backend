/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.compliance.domain.ComplianceRepository
import com.mozgobolt.feature.compliance.domain.ComplianceService
import com.mozgobolt.feature.compliance.domain.model.AcknowledgeTrackingNoticeCommand
import com.mozgobolt.feature.compliance.domain.model.AppendConsentRecord
import com.mozgobolt.feature.compliance.domain.model.ComplianceConstraints
import com.mozgobolt.feature.compliance.domain.model.ComplianceError
import com.mozgobolt.feature.compliance.domain.model.ConsentAction
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import com.mozgobolt.feature.compliance.domain.model.ConsentRecord
import com.mozgobolt.feature.compliance.domain.model.CurrentConsentState
import com.mozgobolt.feature.compliance.domain.model.InsertPolicyAcknowledgement
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentType
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentVersion
import com.mozgobolt.feature.compliance.domain.model.RecordConsentCommand
import com.mozgobolt.feature.compliance.domain.model.TrackingNoticeStatus
import com.mozgobolt.feature.compliance.domain.model.UserPolicyAcknowledgement
import java.time.Clock
import java.time.Instant
import java.util.Locale

private const val DEFAULT_WITHDRAWAL_UI_SURFACE = "api"
private const val WITHDRAWAL_METHOD = "explicit_withdrawal"

class ComplianceServiceI(
    private val complianceRepository: ComplianceRepository,
    private val tx: TransactionalRunner,
    private val companyMembershipRepository: CompanyMembershipRepository,
    private val clock: Clock = Clock.systemUTC(),
) : ComplianceService {
    override suspend fun listCurrentDocuments(language: String?): List<LegalDocumentVersion> {
        val normalizedLanguage =
            language?.run {
                trim().takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)
            }
        return tx.transactional { complianceRepository.findCurrentDocuments(normalizedLanguage) }
    }

    override suspend fun listUserConsents(userId: Long): List<CurrentConsentState> {
        val now = clock.instant()
        return tx.transactional {
            complianceRepository.findLatestConsentByUser(userId).map { latest ->
                val isGranted =
                    latest.action == ConsentAction.GRANTED &&
                        (latest.expiresAt == null || latest.expiresAt.isAfter(now))
                CurrentConsentState(
                    purpose = latest.purpose,
                    granted = isGranted,
                    legalDocumentVersionId = latest.legalDocumentVersionId,
                    updatedAt = latest.occurredAt,
                    expiresAt = latest.expiresAt,
                )
            }
        }
    }

    override suspend fun recordConsent(command: RecordConsentCommand): AppResult<ConsentRecord, ComplianceError> {
        val normalizedSurface = command.uiSurface.trim()
        val normalizedMethod = command.method.trim()
        val occurredAt = clock.instant()
        if (command.expiresAt != null && !command.expiresAt.isAfter(occurredAt)) {
            return AppResult.Error(ComplianceError.INVALID_CONSENT_REQUEST)
        }
        return tx.transactional {
            val document = complianceRepository.findDocumentById(command.legalDocumentVersionId)
            validateConsentDocument(document, occurredAt).mapSuspend { validDocument ->
                complianceRepository.appendConsentRecord(
                    AppendConsentRecord(
                        userId = command.userId,
                        purpose = command.purpose,
                        action = ConsentAction.GRANTED,
                        legalDocumentVersionId = validDocument.id,
                        uiSurface = normalizedSurface,
                        method = normalizedMethod,
                        occurredAt = occurredAt,
                        expiresAt = command.expiresAt,
                    ),
                )
            }
        }
    }

    private fun validateConsentDocument(
        document: LegalDocumentVersion?,
        occurredAt: Instant,
    ): AppResult<LegalDocumentVersion, ComplianceError> =
        when {
            document == null -> {
                AppResult.Error(ComplianceError.DOCUMENT_VERSION_NOT_FOUND)
            }

            document.effectiveAt.isAfter(occurredAt) -> {
                AppResult.Error(ComplianceError.INVALID_CONSENT_REQUEST)
            }

            document.docType == LegalDocumentType.WORKPLACE_TRACKING_NOTICE -> {
                AppResult.Error(ComplianceError.INVALID_CONSENT_REQUEST)
            }

            else -> {
                AppResult.Success(document)
            }
        }

    override suspend fun withdrawConsent(
        userId: Long,
        purpose: ConsentPurpose,
        uiSurface: String,
    ): AppResult<ConsentRecord, ComplianceError> {
        val normalizedSurface = uiSurface.trim().ifEmpty { DEFAULT_WITHDRAWAL_UI_SURFACE }
        val occurredAt = clock.instant()
        return tx.transactional {
            val latest =
                complianceRepository.findLatestConsentForPurpose(userId, purpose)
                    ?: return@transactional AppResult.Error(ComplianceError.DOCUMENT_VERSION_NOT_FOUND)
            // Always append an explicit WITHDRAWN event tied to the prior notice version; never
            // silently fall back to legitimate interest (EDPB 5/2020 paras 117-123).
            val withdrawnRecord =
                complianceRepository.appendConsentRecord(
                    AppendConsentRecord(
                        userId = userId,
                        purpose = purpose,
                        action = ConsentAction.WITHDRAWN,
                        legalDocumentVersionId = latest.legalDocumentVersionId,
                        uiSurface = normalizedSurface,
                        method = WITHDRAWAL_METHOD,
                        occurredAt = occurredAt,
                        expiresAt = null,
                    ),
                )
            AppResult.Success(withdrawnRecord)
        }
    }

    override suspend fun getTrackingNoticeStatus(
        userId: Long,
        companyId: Long,
        language: String?,
    ): AppResult<TrackingNoticeStatus, ComplianceError> {
        val normalizedLanguage =
            language?.run {
                trim().takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)
            }
        return tx.transactional {
            verifyCompanyMembership(userId, companyId)?.let { return@transactional AppResult.Error(it) }
            val currentDocs =
                complianceRepository.findCurrentDocumentsByType(
                    docType = LegalDocumentType.WORKPLACE_TRACKING_NOTICE,
                    language = null,
                )
            if (currentDocs.isEmpty()) {
                return@transactional AppResult.Success(
                    TrackingNoticeStatus(
                        companyId = companyId,
                        documentVersion = null,
                        acknowledged = true,
                        acknowledgedAt = null,
                    ),
                )
            }
            val latestDoc = currentDocs.maxWith(compareBy<LegalDocumentVersion> { it.effectiveAt }.thenBy { it.id })
            val latestVersionDocs = currentDocs.filter { it.version == latestDoc.version }
            val latestVersionIds = latestVersionDocs.map { it.id }
            val displayDoc =
                normalizedLanguage?.let { lang ->
                    latestVersionDocs.firstOrNull { it.language.equals(lang, ignoreCase = true) }
                } ?: latestDoc
            val latestAck =
                complianceRepository
                    .findAcknowledgementsForDocumentIds(
                        userId = userId,
                        companyId = companyId,
                        legalDocumentVersionIds = latestVersionIds,
                    )
                    .firstOrNull()
            AppResult.Success(
                TrackingNoticeStatus(
                    companyId = companyId,
                    documentVersion = displayDoc,
                    acknowledged = latestAck != null,
                    acknowledgedAt = latestAck?.acknowledgedAt,
                ),
            )
        }
    }

    override suspend fun acknowledgeTrackingNotice(
        command: AcknowledgeTrackingNoticeCommand,
    ): AppResult<UserPolicyAcknowledgement, ComplianceError> {
        val capacity = command.actorCapacity.trim()
        if (capacity !in ComplianceConstraints.ALLOWED_ACTOR_CAPACITIES) {
            return AppResult.Error(ComplianceError.INVALID_ACTOR_CAPACITY)
        }
        val acknowledgedAt = clock.instant()
        return tx.transactional {
            verifyCompanyMembership(command.userId, command.companyId)?.let {
                return@transactional AppResult.Error(it)
            }
            val document = complianceRepository.findDocumentById(command.legalDocumentVersionId)
            when {
                document == null -> {
                    AppResult.Error(ComplianceError.DOCUMENT_VERSION_NOT_FOUND)
                }

                document.docType != LegalDocumentType.WORKPLACE_TRACKING_NOTICE -> {
                    AppResult.Error(ComplianceError.INVALID_DOCUMENT_TYPE)
                }

                document.effectiveAt.isAfter(acknowledgedAt) -> {
                    AppResult.Error(ComplianceError.INVALID_CONSENT_REQUEST)
                }

                else -> {
                    val acknowledgement =
                        complianceRepository.insertAcknowledgementIfAbsent(
                            InsertPolicyAcknowledgement(
                                userId = command.userId,
                                companyId = command.companyId,
                                actorCapacity = capacity,
                                legalDocumentVersionId = document.id,
                                noticeSha256 = document.contentSha256,
                                acknowledgedAt = acknowledgedAt,
                            ),
                        )
                    AppResult.Success(acknowledgement)
                }
            }
        }
    }

    override suspend fun hasAcknowledgedCurrentTrackingNotice(
        userId: Long,
        companyId: Long,
    ): Boolean =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            val currentDocs =
                complianceRepository.findCurrentDocumentsByType(
                    docType = LegalDocumentType.WORKPLACE_TRACKING_NOTICE,
                    language = null,
                )
            if (currentDocs.isEmpty()) return@transactional true
            val latestDoc = currentDocs.maxWith(compareBy<LegalDocumentVersion> { it.effectiveAt }.thenBy { it.id })
            val latestVersionIds = currentDocs.filter { it.version == latestDoc.version }.map { it.id }
            complianceRepository
                .findAcknowledgementsForDocumentIds(
                    userId = userId,
                    companyId = companyId,
                    legalDocumentVersionIds = latestVersionIds,
                )
                .isNotEmpty()
        }

    private suspend fun verifyCompanyMembership(
        userId: Long,
        companyId: Long,
    ): ComplianceError? {
        setTenantCompanyIdInCurrentTransaction(companyId)
        return if (companyMembershipRepository.find(companyId, userId) == null) {
            ComplianceError.NOT_A_MEMBER
        } else {
            null
        }
    }
}
