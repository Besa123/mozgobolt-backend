/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.data.repository

import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.feature.compliance.data.database.ConsentRecordsTable
import com.mozgobolt.feature.compliance.data.database.LegalDocumentVersionsTable
import com.mozgobolt.feature.compliance.data.database.UserPolicyAcknowledgementsTable
import com.mozgobolt.feature.compliance.data.mapper.toConsentRecord
import com.mozgobolt.feature.compliance.data.mapper.toLegalDocumentVersion
import com.mozgobolt.feature.compliance.data.mapper.toUserPolicyAcknowledgement
import com.mozgobolt.feature.compliance.domain.ComplianceRepository
import com.mozgobolt.feature.compliance.domain.model.ConsentAction
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import com.mozgobolt.feature.compliance.domain.model.ConsentRecord
import com.mozgobolt.feature.compliance.domain.model.InsertPolicyAcknowledgement
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentType
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentVersion
import com.mozgobolt.feature.compliance.domain.model.UserPolicyAcknowledgement
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import java.time.Instant
import java.util.Locale

private val LEGAL_DOCUMENT_COLUMNS =
    listOf(
        LegalDocumentVersionsTable.id,
        LegalDocumentVersionsTable.docType,
        LegalDocumentVersionsTable.language,
        LegalDocumentVersionsTable.version,
        LegalDocumentVersionsTable.contentSha256,
        LegalDocumentVersionsTable.contentText,
        LegalDocumentVersionsTable.effectiveAt,
    )

private val CONSENT_RECORD_COLUMNS =
    listOf(
        ConsentRecordsTable.id,
        ConsentRecordsTable.userId,
        ConsentRecordsTable.purpose,
        ConsentRecordsTable.action,
        ConsentRecordsTable.legalDocumentVersionId,
        ConsentRecordsTable.uiSurface,
        ConsentRecordsTable.method,
        ConsentRecordsTable.occurredAt,
        ConsentRecordsTable.expiresAt,
    )

private val POLICY_ACK_COLUMNS =
    listOf(
        UserPolicyAcknowledgementsTable.id,
        UserPolicyAcknowledgementsTable.userId,
        UserPolicyAcknowledgementsTable.companyId,
        UserPolicyAcknowledgementsTable.actorCapacity,
        UserPolicyAcknowledgementsTable.legalDocumentVersionId,
        UserPolicyAcknowledgementsTable.noticeSha256,
        UserPolicyAcknowledgementsTable.acknowledgedAt,
    )

class ComplianceRepositoryI : ComplianceRepository {
    override suspend fun findCurrentDocuments(language: String?): List<LegalDocumentVersion> {
        val now = PostgresDatabaseClock.now()
        val normalizedLanguage =
            language?.run {
                trim().takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)
            }
        val query =
            LegalDocumentVersionsTable
                .select(LEGAL_DOCUMENT_COLUMNS)
                .where { LegalDocumentVersionsTable.effectiveAt lessEq now }
        if (normalizedLanguage != null) {
            query.andWhere { LegalDocumentVersionsTable.language eq normalizedLanguage }
        }
        return query
            .orderBy(
                LegalDocumentVersionsTable.effectiveAt to SortOrder.DESC,
                LegalDocumentVersionsTable.id to SortOrder.DESC,
            ).map { it.toLegalDocumentVersion() }
            .distinctBy { it.docType to it.language }
            .sortedWith(compareBy({ it.docType.name }, { it.language }))
    }

    override suspend fun findCurrentDocumentsByType(
        docType: LegalDocumentType,
        language: String?,
    ): List<LegalDocumentVersion> {
        val now = PostgresDatabaseClock.now()
        val normalizedLanguage =
            language?.run {
                trim().takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)
            }
        val query =
            LegalDocumentVersionsTable
                .select(LEGAL_DOCUMENT_COLUMNS)
                .where {
                    (LegalDocumentVersionsTable.docType eq docType) and
                        (LegalDocumentVersionsTable.effectiveAt lessEq now)
                }
        if (normalizedLanguage != null) {
            query.andWhere { LegalDocumentVersionsTable.language eq normalizedLanguage }
        }
        return query
            .orderBy(
                LegalDocumentVersionsTable.effectiveAt to SortOrder.DESC,
                LegalDocumentVersionsTable.id to SortOrder.DESC,
            ).map { it.toLegalDocumentVersion() }
            .distinctBy { it.language }
            .sortedBy { it.language }
    }

    override suspend fun findDocumentById(id: Long): LegalDocumentVersion? =
        LegalDocumentVersionsTable
            .select(LEGAL_DOCUMENT_COLUMNS)
            .where { LegalDocumentVersionsTable.id eq id }
            .singleOrNull()
            ?.toLegalDocumentVersion()

    // Matches the explicit 8-column append-only consent record boundary required by ComplianceRepository.
    @Suppress("LongParameterList")
    override suspend fun appendConsentRecord(
        userId: Long,
        purpose: ConsentPurpose,
        action: ConsentAction,
        legalDocumentVersionId: Long,
        uiSurface: String,
        method: String,
        occurredAt: Instant,
        expiresAt: Instant?,
    ): ConsentRecord {
        val insertedId =
            ConsentRecordsTable.insert { row ->
                row[ConsentRecordsTable.userId] = userId
                row[ConsentRecordsTable.purpose] = purpose
                row[ConsentRecordsTable.action] = action
                row[ConsentRecordsTable.legalDocumentVersionId] = legalDocumentVersionId
                row[ConsentRecordsTable.uiSurface] = uiSurface
                row[ConsentRecordsTable.method] = method
                row[ConsentRecordsTable.occurredAt] = occurredAt
                row[ConsentRecordsTable.expiresAt] = expiresAt
            }[ConsentRecordsTable.id].value

        return ConsentRecord(
            id = insertedId,
            userId = userId,
            purpose = purpose,
            action = action,
            legalDocumentVersionId = legalDocumentVersionId,
            uiSurface = uiSurface,
            method = method,
            occurredAt = occurredAt,
            expiresAt = expiresAt,
        )
    }

    override suspend fun findLatestConsentByUser(userId: Long): List<ConsentRecord> =
        ConsentRecordsTable
            .select(CONSENT_RECORD_COLUMNS)
            .where { ConsentRecordsTable.userId eq userId }
            .orderBy(
                ConsentRecordsTable.occurredAt to SortOrder.DESC,
                ConsentRecordsTable.id to SortOrder.DESC,
            ).map { it.toConsentRecord() }
            .distinctBy { it.purpose }
            .sortedBy { it.purpose.name }

    override suspend fun findLatestConsentForPurpose(
        userId: Long,
        purpose: ConsentPurpose,
    ): ConsentRecord? =
        ConsentRecordsTable
            .select(CONSENT_RECORD_COLUMNS)
            .where {
                (ConsentRecordsTable.userId eq userId) and (ConsentRecordsTable.purpose eq purpose)
            }.orderBy(
                ConsentRecordsTable.occurredAt to SortOrder.DESC,
                ConsentRecordsTable.id to SortOrder.DESC,
            ).limit(1)
            .singleOrNull()
            ?.toConsentRecord()

    override suspend fun findAcknowledgement(
        userId: Long,
        companyId: Long,
        legalDocumentVersionId: Long,
    ): UserPolicyAcknowledgement? =
        UserPolicyAcknowledgementsTable
            .select(POLICY_ACK_COLUMNS)
            .where {
                (UserPolicyAcknowledgementsTable.userId eq userId) and
                    (UserPolicyAcknowledgementsTable.companyId eq companyId) and
                    (UserPolicyAcknowledgementsTable.legalDocumentVersionId eq legalDocumentVersionId)
            }.singleOrNull()
            ?.toUserPolicyAcknowledgement()

    override suspend fun findAcknowledgementsForDocumentIds(
        userId: Long,
        companyId: Long,
        legalDocumentVersionIds: List<Long>,
    ): List<UserPolicyAcknowledgement> {
        if (legalDocumentVersionIds.isEmpty()) return emptyList()
        return UserPolicyAcknowledgementsTable
            .select(POLICY_ACK_COLUMNS)
            .where {
                (UserPolicyAcknowledgementsTable.userId eq userId) and
                    (UserPolicyAcknowledgementsTable.companyId eq companyId) and
                    (UserPolicyAcknowledgementsTable.legalDocumentVersionId inList legalDocumentVersionIds)
            }.orderBy(UserPolicyAcknowledgementsTable.acknowledgedAt to SortOrder.DESC)
            .map { it.toUserPolicyAcknowledgement() }
    }

    override suspend fun insertAcknowledgementIfAbsent(
        acknowledgement: InsertPolicyAcknowledgement,
    ): UserPolicyAcknowledgement {
        UserPolicyAcknowledgementsTable.insertIgnore { row ->
            row[UserPolicyAcknowledgementsTable.userId] = acknowledgement.userId
            row[UserPolicyAcknowledgementsTable.companyId] = acknowledgement.companyId
            row[UserPolicyAcknowledgementsTable.actorCapacity] = acknowledgement.actorCapacity
            row[UserPolicyAcknowledgementsTable.legalDocumentVersionId] = acknowledgement.legalDocumentVersionId
            row[UserPolicyAcknowledgementsTable.noticeSha256] = acknowledgement.noticeSha256
            row[UserPolicyAcknowledgementsTable.acknowledgedAt] = acknowledgement.acknowledgedAt
        }
        return checkNotNull(
            findAcknowledgement(
                acknowledgement.userId,
                acknowledgement.companyId,
                acknowledgement.legalDocumentVersionId,
            ),
        ) {
            "Tracking notice acknowledgement missing immediately after insertIgnore"
        }
    }
}
