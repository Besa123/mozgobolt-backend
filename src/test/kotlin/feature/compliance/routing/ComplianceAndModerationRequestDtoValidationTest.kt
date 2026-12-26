/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing

import com.mozgobolt.core.domain.validation.ValidationCodes
import com.mozgobolt.feature.compliance.domain.model.ComplianceConstraints
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import com.mozgobolt.feature.compliance.routing.dto.request.RecordConsentRequestDto
import com.mozgobolt.feature.compliance.routing.dto.request.RequestRestrictionRequestDto
import com.mozgobolt.feature.moderation.domain.model.ModerationConstraints
import com.mozgobolt.feature.moderation.domain.model.ModerationTargetType
import com.mozgobolt.feature.moderation.domain.model.ModerationTrack
import com.mozgobolt.feature.moderation.routing.dto.request.SubmitContentReportRequestDto
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ComplianceAndModerationRequestDtoValidationTest {
    @Test
    fun `RecordConsentRequestDto accepts valid payload and rejects invalid fields`() {
        val valid =
            RecordConsentRequestDto(
                purpose = ConsentPurpose.PROXIMITY_ALERTS.name,
                legalDocumentVersionId = 1L,
                uiSurface = "settings_privacy",
                method = "explicit_checkbox",
                expiresAt = "2027-01-01T00:00:00Z",
            )
        assertTrue(valid.validateIssues().isEmpty())

        val blankAndRange =
            RecordConsentRequestDto(
                purpose = " ",
                legalDocumentVersionId = 0L,
                uiSurface = " ",
                method = "a".repeat(ComplianceConstraints.METHOD_MAX_LENGTH + 1),
                expiresAt = "not-an-instant",
            )
        val blankIssues = blankAndRange.validateIssues()
        assertTrue(blankIssues.any { it.pointer == "/purpose" && it.code == ValidationCodes.REQUIRED })
        assertTrue(
            blankIssues.any {
                it.pointer == "/legalDocumentVersionId" && it.code == ValidationCodes.OUT_OF_RANGE
            },
        )
        assertTrue(blankIssues.any { it.pointer == "/uiSurface" && it.code == ValidationCodes.REQUIRED })
        assertTrue(blankIssues.any { it.pointer == "/method" && it.code == ValidationCodes.TOO_LONG })
        assertTrue(blankIssues.any { it.pointer == "/expiresAt" && it.code == ValidationCodes.INVALID_FORMAT })

        val badFormats =
            RecordConsentRequestDto(
                purpose = "UNKNOWN_PURPOSE",
                legalDocumentVersionId = 1L,
                uiSurface = " padded ",
                method = "bad\u0007ctrl",
                expiresAt = " ",
            )
        val formatIssues = badFormats.validateIssues()
        assertTrue(formatIssues.any { it.pointer == "/purpose" && it.code == ValidationCodes.INVALID_VALUE })
        assertTrue(formatIssues.any { it.pointer == "/uiSurface" && it.code == ValidationCodes.INVALID_FORMAT })
        assertTrue(formatIssues.any { it.pointer == "/method" && it.code == ValidationCodes.INVALID_FORMAT })
        assertTrue(formatIssues.any { it.pointer == "/expiresAt" && it.code == ValidationCodes.INVALID_FORMAT })
    }

    @Test
    fun `RequestRestrictionRequestDto enforces state and reason bounds`() {
        val validNullReason =
            RequestRestrictionRequestDto(
                state = ProcessingRestrictionState.RESTRICTED_ACCURACY.name,
                reason = null,
            )
        assertTrue(validNullReason.validateIssues().isEmpty())

        val validWithReason =
            RequestRestrictionRequestDto(
                state = ProcessingRestrictionState.RESTRICTED_OBJECTION_PENDING.name,
                reason = "Contesting shift record accuracy",
            )
        assertTrue(validWithReason.validateIssues().isEmpty())

        val blankStateAndReason = RequestRestrictionRequestDto(state = " ", reason = "   ")
        val blankIssues = blankStateAndReason.validateIssues()
        assertEquals(2, blankIssues.size)
        assertTrue(blankIssues.any { it.pointer == "/state" && it.code == ValidationCodes.REQUIRED })
        assertTrue(blankIssues.any { it.pointer == "/reason" && it.code == ValidationCodes.INVALID_VALUE })

        val noneStateTooLong =
            RequestRestrictionRequestDto(
                state = ProcessingRestrictionState.NONE.name,
                reason = "x".repeat(ComplianceConstraints.RESTRICTION_REASON_MAX_LENGTH + 1),
            )
        val longIssues = noneStateTooLong.validateIssues()
        assertTrue(longIssues.any { it.pointer == "/state" && it.code == ValidationCodes.INVALID_VALUE })
        assertTrue(longIssues.any { it.pointer == "/reason" && it.code == ValidationCodes.TOO_LONG })

        val controlCharReason =
            RequestRestrictionRequestDto(
                state = ProcessingRestrictionState.RESTRICTED_OBJECTION_PENDING.name,
                reason = "invalid\u0000char",
            )
        val ctrlIssues = controlCharReason.validateIssues()
        assertTrue(ctrlIssues.any { it.pointer == "/reason" && it.code == ValidationCodes.INVALID_FORMAT })
    }

    @Test
    fun `SubmitContentReportRequestDto accepts valid payloads and skips reporter checks for CSAM`() {
        val valid =
            SubmitContentReportRequestDto(
                track = ModerationTrack.DSA_ART16.name,
                targetType = ModerationTargetType.VEHICLE_PICTURE.name,
                targetId = 10L,
                reason = "Unlawful vehicle photo",
                exactLocation = "/api/v1/live-vehicles/alias-1/picture",
                reporterName = "Kovács Anna",
                reporterEmail = "anna@example.hu",
                isGoodFaithConfirmed = true,
            )
        assertTrue(valid.validateIssues().isEmpty())

        val csamValid =
            SubmitContentReportRequestDto(
                track = ModerationTrack.EKERTV_13_MINOR.name,
                targetType = ModerationTargetType.VEHICLE_PICTURE.name,
                targetId = 10L,
                reason = "Child protection notice",
                exactLocation = "/api/v1/live-vehicles/alias-1/picture",
                reporterName = "   ",
                reporterEmail = " ",
                isGoodFaithConfirmed = true,
                isCsamReport = true,
            )
        assertTrue(csamValid.validateIssues().isEmpty())
    }

    @Test
    fun `SubmitContentReportRequestDto rejects invalid required fields and control characters`() {
        val allInvalid =
            SubmitContentReportRequestDto(
                track = " ",
                targetType = "UNKNOWN_TARGET",
                targetId = 0L,
                reason = " ",
                exactLocation = "x".repeat(ModerationConstraints.EXACT_LOCATION_MAX_LENGTH + 1),
                reporterName = " ",
                reporterEmail = " ",
                isGoodFaithConfirmed = false,
            )
        val invalidPointers = allInvalid.validateIssues().map { it.pointer to it.code }.toSet()
        assertTrue("/track" to ValidationCodes.REQUIRED in invalidPointers)
        assertTrue("/targetType" to ValidationCodes.INVALID_VALUE in invalidPointers)
        assertTrue("/targetId" to ValidationCodes.OUT_OF_RANGE in invalidPointers)
        assertTrue("/reason" to ValidationCodes.REQUIRED in invalidPointers)
        assertTrue("/exactLocation" to ValidationCodes.TOO_LONG in invalidPointers)
        assertTrue("/reporterName" to ValidationCodes.INVALID_VALUE in invalidPointers)
        assertTrue("/reporterEmail" to ValidationCodes.REQUIRED in invalidPointers)
        assertTrue("/isGoodFaithConfirmed" to ValidationCodes.REQUIRED in invalidPointers)

        val controlAndLength =
            SubmitContentReportRequestDto(
                track = "INVALID_TRACK",
                targetType = " ",
                targetId = 1L,
                reason = "bad\u0007reason",
                exactLocation = "bad\u0007location",
                reporterName = "a".repeat(ModerationConstraints.REPORTER_NAME_MAX_LENGTH + 1) + "\u0007",
                reporterEmail = null,
                isGoodFaithConfirmed = true,
            )
        val ctrlPointers = controlAndLength.validateIssues().map { it.pointer to it.code }.toSet()
        assertTrue("/track" to ValidationCodes.INVALID_VALUE in ctrlPointers)
        assertTrue("/targetType" to ValidationCodes.REQUIRED in ctrlPointers)
        assertTrue("/reason" to ValidationCodes.INVALID_FORMAT in ctrlPointers)
        assertTrue("/exactLocation" to ValidationCodes.INVALID_FORMAT in ctrlPointers)
        assertTrue("/reporterName" to ValidationCodes.TOO_LONG in ctrlPointers)
        assertTrue("/reporterName" to ValidationCodes.INVALID_FORMAT in ctrlPointers)
    }
}
