/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.moderation.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.core.domain.validation.EMAIL_MAX_LENGTH
import com.mozgobolt.feature.moderation.domain.model.ContentReportStatus
import com.mozgobolt.feature.moderation.domain.model.ModerationConstraints
import com.mozgobolt.feature.moderation.domain.model.ModerationTargetType
import com.mozgobolt.feature.moderation.domain.model.ModerationTrack
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.inList

/**
 * DSA Art. 16 & Ekertv. § 13 notice-and-action content report intake ledger.
 */
data object ContentReportsTable : LongIdTable("content_reports") {
    val track = enumerationByName<ModerationTrack>("track", ModerationConstraints.ENUM_COLUMN_LENGTH)
    val targetType = enumerationByName<ModerationTargetType>("target_type", ModerationConstraints.ENUM_COLUMN_LENGTH)
    val targetId = long("target_id")
    val reason = text("reason")
    val exactLocation = varchar("exact_location", ModerationConstraints.EXACT_LOCATION_MAX_LENGTH)
    val reporterName = varchar("reporter_name", ModerationConstraints.REPORTER_NAME_MAX_LENGTH).nullable()
    val reporterEmail = varchar("reporter_email", EMAIL_MAX_LENGTH).nullable()
    val isGoodFaithConfirmed = bool("good_faith_confirmed")
    val isReporterIdentitySecret = bool("reporter_identity_secret").default(false)
    val submittedByUserId = long("submitted_by_user_id").nullable()
    val submittedAt = timestamptz("submitted_at")
    val slaDueAt = timestamptz("sla_due_at")
    val status = enumerationByName<ContentReportStatus>("status", ModerationConstraints.ENUM_COLUMN_LENGTH)

    init {
        check("content_reports_track_check") {
            track inList ModerationTrack.entries
        }
        check("content_reports_target_type_check") {
            targetType inList ModerationTargetType.entries
        }
        check("content_reports_status_check") {
            status inList ContentReportStatus.entries
        }
        index("content_reports_status_sla_due_idx", false, status, slaDueAt)
        index("content_reports_target_idx", false, targetType, targetId)
    }
}
