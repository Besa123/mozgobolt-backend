/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.moderation.data.repository

import com.mozgobolt.feature.moderation.data.database.ContentReportsTable
import com.mozgobolt.feature.moderation.domain.ModerationRepository
import com.mozgobolt.feature.moderation.domain.model.ContentReport
import com.mozgobolt.feature.moderation.domain.model.NewContentReport
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update

private val CONTENT_REPORT_COLUMNS =
    listOf(
        ContentReportsTable.id,
        ContentReportsTable.track,
        ContentReportsTable.targetType,
        ContentReportsTable.targetId,
        ContentReportsTable.reason,
        ContentReportsTable.exactLocation,
        ContentReportsTable.reporterName,
        ContentReportsTable.reporterEmail,
        ContentReportsTable.isGoodFaithConfirmed,
        ContentReportsTable.isReporterIdentitySecret,
        ContentReportsTable.submittedByUserId,
        ContentReportsTable.submittedAt,
        ContentReportsTable.slaDueAt,
        ContentReportsTable.status,
    )

class ModerationRepositoryI : ModerationRepository {
    override suspend fun create(report: NewContentReport): ContentReport {
        val insertedId =
            ContentReportsTable.insertAndGetId {
                it[track] = report.track
                it[targetType] = report.targetType
                it[targetId] = report.targetId
                it[reason] = report.reason
                it[exactLocation] = report.exactLocation
                it[reporterName] = report.reporterName
                it[reporterEmail] = report.reporterEmail
                it[isGoodFaithConfirmed] = report.isGoodFaithConfirmed
                it[isReporterIdentitySecret] = report.isReporterIdentitySecret
                it[submittedByUserId] = report.submittedByUserId
                it[submittedAt] = report.submittedAt
                it[slaDueAt] = report.slaDueAt
                it[status] = report.status
            }
        return ContentReport(
            id = insertedId.value,
            track = report.track,
            targetType = report.targetType,
            targetId = report.targetId,
            reason = report.reason,
            exactLocation = report.exactLocation,
            reporterName = report.reporterName,
            reporterEmail = report.reporterEmail,
            isGoodFaithConfirmed = report.isGoodFaithConfirmed,
            isReporterIdentitySecret = report.isReporterIdentitySecret,
            submittedByUserId = report.submittedByUserId,
            submittedAt = report.submittedAt,
            slaDueAt = report.slaDueAt,
            status = report.status,
        )
    }

    override suspend fun findById(reportId: Long): ContentReport? =
        ContentReportsTable
            .select(CONTENT_REPORT_COLUMNS)
            .where { ContentReportsTable.id eq reportId }
            .singleOrNull()
            ?.toContentReport()

    override suspend fun anonymizeReportsSubmittedBy(userId: Long): Int =
        ContentReportsTable.update(
            where = { ContentReportsTable.submittedByUserId eq userId },
        ) {
            it[submittedByUserId] = null
            it[reporterName] = null
            it[reporterEmail] = null
        }
}

private fun ResultRow.toContentReport(): ContentReport =
    ContentReport(
        id = this[ContentReportsTable.id].value,
        track = this[ContentReportsTable.track],
        targetType = this[ContentReportsTable.targetType],
        targetId = this[ContentReportsTable.targetId],
        reason = this[ContentReportsTable.reason],
        exactLocation = this[ContentReportsTable.exactLocation],
        reporterName = this[ContentReportsTable.reporterName],
        reporterEmail = this[ContentReportsTable.reporterEmail],
        isGoodFaithConfirmed = this[ContentReportsTable.isGoodFaithConfirmed],
        isReporterIdentitySecret = this[ContentReportsTable.isReporterIdentitySecret],
        submittedByUserId = this[ContentReportsTable.submittedByUserId],
        submittedAt = this[ContentReportsTable.submittedAt],
        slaDueAt = this[ContentReportsTable.slaDueAt],
        status = this[ContentReportsTable.status],
    )
