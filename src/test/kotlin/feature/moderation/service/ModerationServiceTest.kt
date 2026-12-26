/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.moderation.service

import com.mozgobolt.core.data.validator.StandardEmailValidator
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.moderation.domain.ModerationRepository
import com.mozgobolt.feature.moderation.domain.model.ContentReport
import com.mozgobolt.feature.moderation.domain.model.ContentReportStatus
import com.mozgobolt.feature.moderation.domain.model.ModerationError
import com.mozgobolt.feature.moderation.domain.model.ModerationTargetType
import com.mozgobolt.feature.moderation.domain.model.ModerationTrack
import com.mozgobolt.feature.moderation.domain.model.NewContentReport
import com.mozgobolt.feature.moderation.domain.model.SubmitContentReportCommand
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

private class FakeModerationRepository : ModerationRepository {
    val stored = mutableListOf<ContentReport>()
    private var nextId = 1L

    override suspend fun create(report: NewContentReport): ContentReport {
        val saved =
            ContentReport(
                id = nextId++,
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
        stored += saved
        return saved
    }

    override suspend fun findById(reportId: Long): ContentReport? = stored.find { it.id == reportId }

    override suspend fun anonymizeReportsSubmittedBy(userId: Long): Int {
        var updated = 0
        stored.replaceAll { report ->
            if (report.submittedByUserId == userId) {
                updated++
                report.copy(
                    submittedByUserId = null,
                    reporterName = null,
                    reporterEmail = null,
                )
            } else {
                report
            }
        }
        return updated
    }
}

class ModerationServiceTest {
    private val fixedNow = Instant.parse("2026-12-26T10:00:00Z")
    private val fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC)

    private fun newService(repository: FakeModerationRepository = FakeModerationRepository()) =
        ModerationServiceI(
            moderationRepository = repository,
            emailValidator = StandardEmailValidator(),
            tx = NoopTransactionalRunner(),
            clock = fixedClock,
        )

    @Test
    fun `submitReport computes exact SLA and identity secrecy across all 4 moderation tracks`() {
        runBlocking {
            val expectedByTrack =
                mapOf(
                    ModerationTrack.EKERTV_13_IP to (fixedNow.plusSeconds(12 * 3600) to false),
                    ModerationTrack.EKERTV_13_MINOR to (fixedNow.plusSeconds(24 * 3600) to true),
                    ModerationTrack.AUTHORITY_ORDER to (fixedNow.plusSeconds(24 * 3600) to false),
                    ModerationTrack.DSA_ART16 to (fixedNow.plusSeconds(72 * 3600) to false),
                )

            expectedByTrack.forEach { (track, expectations) ->
                val (expectedSla, expectedSecret) = expectations
                val repo = FakeModerationRepository()
                val service = newService(repo)
                val report =
                    service
                        .submitReport(
                            SubmitContentReportCommand(
                                track = track,
                                targetType = ModerationTargetType.VEHICLE_PICTURE,
                                targetId = 42L,
                                reason = "Unauthorized image or unlawful content",
                                exactLocation = "/api/v1/vehicles/42/picture",
                                reporterName = "Reporter Name",
                                reporterEmail = "Reporter@Example.COM",
                                isGoodFaithConfirmed = true,
                            ),
                        ).fold(onSuccess = { it }, onError = { fail("expected success for $track: $it") })

                assertEquals(track, report.track)
                assertEquals(ContentReportStatus.OPEN, report.status)
                assertEquals(fixedNow, report.submittedAt)
                assertEquals(expectedSla, report.slaDueAt)
                assertEquals(expectedSecret, report.isReporterIdentitySecret)
                assertEquals("reporter@example.com", report.reporterEmail)
                assertEquals("Reporter Name", report.reporterName)
            }
        }
    }

    @Test
    fun `CSAM report strips reporterName and reporterEmail per DSA Art 16(2)(c)`() {
        runBlocking {
            val repo = FakeModerationRepository()
            val service = newService(repo)

            val report =
                service
                    .submitReport(
                        SubmitContentReportCommand(
                            track = ModerationTrack.DSA_ART16,
                            targetType = ModerationTargetType.VEHICLE_PICTURE,
                            targetId = 99L,
                            reason = "Suspected CSAM content",
                            exactLocation = "/api/v1/vehicles/99/picture",
                            reporterName = "Should Be Stripped",
                            reporterEmail = "stripme@example.com",
                            isGoodFaithConfirmed = true,
                            isCsamReport = true,
                            submittedByUserId = 123L,
                        ),
                    ).fold(onSuccess = { it }, onError = { fail("expected success: $it") })

            assertNull(report.reporterName)
            assertNull(report.reporterEmail)
            assertNull(report.submittedByUserId)
            assertNull(repo.stored.single().reporterName)
            assertNull(repo.stored.single().reporterEmail)
            assertNull(repo.stored.single().submittedByUserId)
        }
    }

    @Test
    fun `anonymous report without reporterName or reporterEmail succeeds under EDPB 3_2025`() {
        runBlocking {
            val repo = FakeModerationRepository()
            val service = newService(repo)

            val report =
                service
                    .submitReport(
                        SubmitContentReportCommand(
                            track = ModerationTrack.EKERTV_13_MINOR,
                            targetType = ModerationTargetType.COMPANY,
                            targetId = 7L,
                            reason = "Harmful content to minors",
                            exactLocation = "/api/v1/companies/7",
                            reporterName = null,
                            reporterEmail = null,
                            isGoodFaithConfirmed = true,
                        ),
                    ).fold(onSuccess = { it }, onError = { fail("expected success: $it") })

            assertNull(report.reporterName)
            assertNull(report.reporterEmail)
            assertTrue(report.isReporterIdentitySecret)
        }
    }

    @Test
    fun `missing good faith confirmation or invalid email is rejected without persisting`() {
        runBlocking {
            val repo = FakeModerationRepository()
            val service = newService(repo)

            val noGoodFaith =
                service.submitReport(
                    SubmitContentReportCommand(
                        track = ModerationTrack.DSA_ART16,
                        targetType = ModerationTargetType.VEHICLE,
                        targetId = 1L,
                        reason = "Valid reason",
                        exactLocation = "/api/v1/vehicles/1",
                        isGoodFaithConfirmed = false,
                    ),
                )
            assertEquals(AppResult.Error(ModerationError.GOOD_FAITH_CONFIRMATION_REQUIRED), noGoodFaith)

            val badEmail =
                service.submitReport(
                    SubmitContentReportCommand(
                        track = ModerationTrack.DSA_ART16,
                        targetType = ModerationTargetType.VEHICLE,
                        targetId = 1L,
                        reason = "Valid reason",
                        exactLocation = "/api/v1/vehicles/1",
                        reporterEmail = "not-an-email",
                        isGoodFaithConfirmed = true,
                    ),
                )
            assertEquals(AppResult.Error(ModerationError.INVALID_REPORTER_EMAIL), badEmail)
            assertFalse(repo.stored.isNotEmpty())
        }
    }
}
