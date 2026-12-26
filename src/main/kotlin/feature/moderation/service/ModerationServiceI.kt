/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.moderation.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.validation.EmailValidator
import com.mozgobolt.feature.moderation.domain.ModerationRepository
import com.mozgobolt.feature.moderation.domain.ModerationService
import com.mozgobolt.feature.moderation.domain.model.ContentReport
import com.mozgobolt.feature.moderation.domain.model.ContentReportStatus
import com.mozgobolt.feature.moderation.domain.model.ModerationConstraints
import com.mozgobolt.feature.moderation.domain.model.ModerationError
import com.mozgobolt.feature.moderation.domain.model.ModerationTrack
import com.mozgobolt.feature.moderation.domain.model.NewContentReport
import com.mozgobolt.feature.moderation.domain.model.SubmitContentReportCommand
import java.time.Clock
import java.time.Duration

private val CONTROL_OR_FORMAT_CHARS = Regex("""[\p{Cc}\p{Cf}]""")

class ModerationServiceI(
    private val moderationRepository: ModerationRepository,
    private val emailValidator: EmailValidator,
    private val tx: TransactionalRunner,
    private val clock: Clock = Clock.systemUTC(),
) : ModerationService {
    override suspend fun submitReport(command: SubmitContentReportCommand): AppResult<ContentReport, ModerationError> =
        buildValidatedReport(command).fold(
            onError = { error -> AppResult.Error(error) },
            onSuccess = { newReport ->
                val created =
                    tx.transactional {
                        setSystemRlsScopeInCurrentTransaction()
                        moderationRepository.create(newReport)
                    }
                AppResult.Success(created)
            },
        )

    private fun buildValidatedReport(
        command: SubmitContentReportCommand,
    ): AppResult<NewContentReport, ModerationError> =
        validateCoreFields(command).flatMap { (reason, exactLocation) ->
            resolveReporterIdentity(command).map { (reporterName, reporterEmail) ->
                val submittedAt = clock.instant()
                NewContentReport(
                    track = command.track,
                    targetType = command.targetType,
                    targetId = command.targetId,
                    reason = reason,
                    exactLocation = exactLocation,
                    reporterName = reporterName,
                    reporterEmail = reporterEmail,
                    isGoodFaithConfirmed = true,
                    isReporterIdentitySecret = command.track == ModerationTrack.EKERTV_13_MINOR,
                    submittedByUserId = if (command.isCsamReport) null else command.submittedByUserId,
                    submittedAt = submittedAt,
                    slaDueAt = submittedAt.plus(slaDurationForTrack(command.track)),
                    status = ContentReportStatus.OPEN,
                )
            }
        }

    private fun validateCoreFields(
        command: SubmitContentReportCommand,
    ): AppResult<Pair<String, String>, ModerationError> {
        val reason = normalizeBoundedText(command.reason, ModerationConstraints.REASON_MAX_LENGTH)
        val exactLocation =
            normalizeBoundedText(command.exactLocation, ModerationConstraints.EXACT_LOCATION_MAX_LENGTH)
        return when {
            !command.isGoodFaithConfirmed -> AppResult.Error(ModerationError.GOOD_FAITH_CONFIRMATION_REQUIRED)
            command.targetId <= 0L -> AppResult.Error(ModerationError.INVALID_TARGET_ID)
            reason == null -> AppResult.Error(ModerationError.INVALID_REASON)
            exactLocation == null -> AppResult.Error(ModerationError.INVALID_EXACT_LOCATION)
            else -> AppResult.Success(reason to exactLocation)
        }
    }

    private fun resolveReporterIdentity(
        command: SubmitContentReportCommand,
    ): AppResult<Pair<String?, String?>, ModerationError> {
        if (command.isCsamReport) {
            return AppResult.Success(null to null)
        }
        return resolveReporterName(command.reporterName).flatMap { name ->
            resolveReporterEmail(command.reporterEmail).map { email -> name to email }
        }
    }

    private fun resolveReporterName(rawName: String?): AppResult<String?, ModerationError> {
        if (rawName == null) {
            return AppResult.Success(null)
        }
        val normalized = normalizeBoundedText(rawName, ModerationConstraints.REPORTER_NAME_MAX_LENGTH)
        return if (normalized == null) {
            AppResult.Error(ModerationError.INVALID_REPORTER_NAME)
        } else {
            AppResult.Success(normalized)
        }
    }

    private fun resolveReporterEmail(rawEmail: String?): AppResult<String?, ModerationError> {
        if (rawEmail == null) {
            return AppResult.Success(null)
        }
        val normalized = emailValidator.normalize(rawEmail)
        return if (emailValidator.isValid(normalized)) {
            AppResult.Success(normalized)
        } else {
            AppResult.Error(ModerationError.INVALID_REPORTER_EMAIL)
        }
    }
}

private fun normalizeBoundedText(
    raw: String,
    maxLength: Int,
): String? {
    val trimmed = raw.trim()
    val hasControlChars = raw.contains(CONTROL_OR_FORMAT_CHARS)
    val isOutOfBounds = trimmed.isEmpty() || trimmed.length > maxLength
    return if (hasControlChars || isOutOfBounds) null else trimmed
}

private fun slaDurationForTrack(track: ModerationTrack): Duration =
    when (track) {
        ModerationTrack.EKERTV_13_IP -> Duration.ofHours(ModerationConstraints.IP_SLA_HOURS)
        ModerationTrack.EKERTV_13_MINOR -> Duration.ofHours(ModerationConstraints.MINOR_AND_AUTHORITY_SLA_HOURS)
        ModerationTrack.AUTHORITY_ORDER -> Duration.ofHours(ModerationConstraints.MINOR_AND_AUTHORITY_SLA_HOURS)
        ModerationTrack.DSA_ART16 -> Duration.ofHours(ModerationConstraints.DSA_DEFAULT_SLA_HOURS)
    }
