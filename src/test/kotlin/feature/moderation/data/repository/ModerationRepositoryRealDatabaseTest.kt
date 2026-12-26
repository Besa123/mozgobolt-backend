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
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.domain.model.UserRole
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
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

    @Test
    fun `anonymizeReportsSubmittedBy clears PII strictly by submittedByUserId without matching reporterEmail`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val fixedNow = Instant.parse("2026-12-26T10:00:00Z")
            val repository = ModerationRepositoryI()
            val userRepo = UserRepositoryI()
            val service =
                ModerationServiceI(
                    moderationRepository = repository,
                    emailValidator = StandardEmailValidator(),
                    tx = tx,
                    clock = Clock.fixed(fixedNow, ZoneOffset.UTC),
                )

            val (userAId, userBId) =
                tx.transactional {
                    val userA =
                        checkNotNull(
                            userRepo.createUser(
                                email = "reportera@example.com",
                                password = "hash-${UUID.randomUUID()}",
                                name = "Reporter A",
                                role = UserRole.BUYER,
                            ),
                        )
                    val userB =
                        checkNotNull(
                            userRepo.createUser(
                                email = "reporterb@example.com",
                                password = "hash-${UUID.randomUUID()}",
                                name = "Reporter B",
                                role = UserRole.BUYER,
                            ),
                        )
                    userA.id to userB.id
                }

            val ownReport =
                service
                    .submitReport(
                        SubmitContentReportCommand(
                            track = ModerationTrack.DSA_ART16,
                            targetType = ModerationTargetType.VEHICLE,
                            targetId = 10L,
                            reason = "Report by user A",
                            exactLocation = "/api/v1/vehicles/10",
                            reporterName = "Reporter A",
                            reporterEmail = "reportera@example.com",
                            isGoodFaithConfirmed = true,
                            submittedByUserId = userAId,
                        ),
                    ).fold(onSuccess = { it }, onError = { fail("unexpected error: $it") })

            val anonymousSameEmailReport =
                service
                    .submitReport(
                        SubmitContentReportCommand(
                            track = ModerationTrack.DSA_ART16,
                            targetType = ModerationTargetType.VEHICLE,
                            targetId = 11L,
                            reason = "Anonymous report reusing email",
                            exactLocation = "/api/v1/vehicles/11",
                            reporterName = "Anonymous A",
                            reporterEmail = "reportera@example.com",
                            isGoodFaithConfirmed = true,
                            submittedByUserId = null,
                        ),
                    ).fold(onSuccess = { it }, onError = { fail("unexpected error: $it") })

            val otherUserReport =
                service
                    .submitReport(
                        SubmitContentReportCommand(
                            track = ModerationTrack.DSA_ART16,
                            targetType = ModerationTargetType.VEHICLE,
                            targetId = 12L,
                            reason = "Report by user B",
                            exactLocation = "/api/v1/vehicles/12",
                            reporterName = "Reporter B",
                            reporterEmail = "reporterb@example.com",
                            isGoodFaithConfirmed = true,
                            submittedByUserId = userBId,
                        ),
                    ).fold(onSuccess = { it }, onError = { fail("unexpected error: $it") })

            val anonymizedCount = tx.transactional { repository.anonymizeReportsSubmittedBy(userAId) }
            assertEquals(1, anonymizedCount)

            val ownAfter = requireNotNull(tx.transactional { repository.findById(ownReport.id) })
            assertNull(ownAfter.submittedByUserId)
            assertNull(ownAfter.reporterName)
            assertNull(ownAfter.reporterEmail)
            assertEquals(ownReport.reason, ownAfter.reason)

            val anonAfter = requireNotNull(tx.transactional { repository.findById(anonymousSameEmailReport.id) })
            assertNull(anonAfter.submittedByUserId)
            assertEquals("Anonymous A", anonAfter.reporterName)
            assertEquals("reportera@example.com", anonAfter.reporterEmail)

            val otherAfter = requireNotNull(tx.transactional { repository.findById(otherUserReport.id) })
            assertEquals(userBId, otherAfter.submittedByUserId)
            assertEquals("Reporter B", otherAfter.reporterName)
            assertEquals("reporterb@example.com", otherAfter.reporterEmail)
        }
    }
}
