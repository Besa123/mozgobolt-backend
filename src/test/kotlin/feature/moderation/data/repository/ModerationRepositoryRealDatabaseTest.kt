/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.moderation.data.repository

import com.mozgobolt.core.data.validator.StandardEmailValidator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.moderation.domain.model.ContentReportStatus
import com.mozgobolt.feature.moderation.domain.model.ModerationTargetType
import com.mozgobolt.feature.moderation.domain.model.ModerationTrack
import com.mozgobolt.feature.moderation.domain.model.SubmitContentReportCommand
import com.mozgobolt.feature.moderation.service.ModerationServiceI
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class ModerationRepositoryRealDatabaseTest {
    @Test
    fun `content_reports table persists all tracks, CSAM PII stripping, and minor secrecy in PostgreSQL`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val fixedNow = Instant.parse("2026-12-26T10:00:00Z")
            val repository = ModerationRepositoryI()
            val service =
                ModerationServiceI(
                    moderationRepository = repository,
                    emailValidator = StandardEmailValidator(),
                    tx = tx,
                    clock = Clock.fixed(fixedNow, ZoneOffset.UTC),
                )

            val minorCreated =
                service
                    .submitReport(
                        SubmitContentReportCommand(
                            track = ModerationTrack.EKERTV_13_MINOR,
                            targetType = ModerationTargetType.VEHICLE,
                            targetId = 42L,
                            reason = "Content harmful to minors",
                            exactLocation = "/api/v1/vehicles/42",
                            reporterName = "Reporter",
                            reporterEmail = "reporter@example.com",
                            isGoodFaithConfirmed = true,
                        ),
                    ).fold(onSuccess = { it }, onError = { fail("unexpected error: $it") })

            val minorPersisted = requireNotNull(tx.transactional { repository.findById(minorCreated.id) })
            assertEquals(ModerationTrack.EKERTV_13_MINOR, minorPersisted.track)
            assertEquals(ContentReportStatus.OPEN, minorPersisted.status)
            assertTrue(minorPersisted.isReporterIdentitySecret)
            assertEquals(fixedNow.plusSeconds(24 * 3600), minorPersisted.slaDueAt)

            val csamCreated =
                service
                    .submitReport(
                        SubmitContentReportCommand(
                            track = ModerationTrack.DSA_ART16,
                            targetType = ModerationTargetType.VEHICLE_PICTURE,
                            targetId = 77L,
                            reason = "CSAM report",
                            exactLocation = "/api/v1/vehicles/77/picture",
                            reporterName = "Must Strip",
                            reporterEmail = "strip@example.com",
                            isGoodFaithConfirmed = true,
                            isCsamReport = true,
                        ),
                    ).fold(onSuccess = { it }, onError = { fail("unexpected error: $it") })

            val csamPersisted = requireNotNull(tx.transactional { repository.findById(csamCreated.id) })
            assertNull(csamPersisted.reporterName)
            assertNull(csamPersisted.reporterEmail)
            assertEquals(fixedNow.plusSeconds(72 * 3600), csamPersisted.slaDueAt)
        }
    }
}
