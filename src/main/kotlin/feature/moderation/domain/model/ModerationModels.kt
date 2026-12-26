/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.moderation.domain.model

import java.time.Instant

object ModerationConstraints {
    const val ENUM_COLUMN_LENGTH = 32
    const val REASON_MAX_LENGTH = 2_000
    const val EXACT_LOCATION_MAX_LENGTH = 500
    const val REPORTER_NAME_MAX_LENGTH = 120
    const val IP_SLA_HOURS = 12L
    const val MINOR_AND_AUTHORITY_SLA_HOURS = 24L
    const val DSA_DEFAULT_SLA_HOURS = 72L
}

enum class ModerationTrack {
    DSA_ART16,
    EKERTV_13_IP,
    EKERTV_13_MINOR,
    AUTHORITY_ORDER,
}

enum class ModerationTargetType {
    VEHICLE,
    VEHICLE_PICTURE,
    COMPANY,
}

enum class ContentReportStatus {
    OPEN,
    ACTIONED,
    REJECTED,
    RESTORED,
}

enum class ModerationError {
    GOOD_FAITH_CONFIRMATION_REQUIRED,
    INVALID_TARGET_ID,
    INVALID_REASON,
    INVALID_EXACT_LOCATION,
    INVALID_REPORTER_NAME,
    INVALID_REPORTER_EMAIL,
}

data class SubmitContentReportCommand(
    val track: ModerationTrack = ModerationTrack.DSA_ART16,
    val targetType: ModerationTargetType,
    val targetId: Long,
    val reason: String,
    val exactLocation: String,
    val reporterName: String? = null,
    val reporterEmail: String? = null,
    val isGoodFaithConfirmed: Boolean,
    val isCsamReport: Boolean = false,
    val submittedByUserId: Long? = null,
)

data class NewContentReport(
    val track: ModerationTrack,
    val targetType: ModerationTargetType,
    val targetId: Long,
    val reason: String,
    val exactLocation: String,
    val reporterName: String?,
    val reporterEmail: String?,
    val isGoodFaithConfirmed: Boolean,
    val isReporterIdentitySecret: Boolean,
    val submittedByUserId: Long?,
    val submittedAt: Instant,
    val slaDueAt: Instant,
    val status: ContentReportStatus,
)

data class ContentReport(
    val id: Long,
    val track: ModerationTrack,
    val targetType: ModerationTargetType,
    val targetId: Long,
    val reason: String,
    val exactLocation: String,
    val reporterName: String?,
    val reporterEmail: String?,
    val isGoodFaithConfirmed: Boolean,
    val isReporterIdentitySecret: Boolean,
    val submittedByUserId: Long?,
    val submittedAt: Instant,
    val slaDueAt: Instant,
    val status: ContentReportStatus,
)
