/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.user.domain.model.VerifyEmailError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

class UserServiceResendVerificationTest {
    @Test
    fun `resending verification for an unknown user id fails cleanly`() {
        runBlocking {
            val harness = newHarness()

            val result = harness.service.resendVerificationEmail(userId = 404)

            assertError(VerifyEmailError.INVALID_TOKEN, result)
        }
    }

    @Test
    fun `resending verification for an already-verified account is rejected`() {
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "user@example.com",
                    password = "Str0ngPassphrase1",
                    verified = true,
                )

            val result = harness.service.resendVerificationEmail(user.id)

            assertError(VerifyEmailError.ALREADY_VERIFIED, result)
        }
    }

    @Test
    fun `resending verification invalidates the original token and issues a working new one`() {
        runBlocking {
            val harness = newHarness()
            val initialNow = Instant.parse("2026-03-01T00:00:00Z")
            harness.repository.databaseNow = initialNow
            harness.service.createUser(
                password = "Str0ngPassphrase1",
                email = "user@example.com",
                name = "User",
                role = UserRole.BUYER,
            )
            val originalToken =
                harness.emailOutbox.verificationEmails
                    .single()
                    .rawToken
            val user = assertNotNull(harness.repository.findUser("user@example.com"))
            val databaseNow = initialNow.plusSeconds(VERIFICATION_RESEND_COOLDOWN_SECONDS)
            harness.repository.databaseNow = databaseNow

            harness.service
                .resendVerificationEmail(user.id)
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            val verificationExpirationHours =
                harness.appConfig
                    .email
                    .verificationTokenExpirationHours
            val expectedExpiry =
                databaseNow.plus(verificationExpirationHours, ChronoUnit.HOURS)
            val queuedExpiry =
                harness.emailOutbox.verificationEmails
                    .last()
                    .expiresAt
            assertEquals(expectedExpiry, queuedExpiry)
            val newToken =
                harness.emailOutbox.verificationEmails
                    .last()
                    .rawToken

            assertNotEquals(originalToken, newToken)
            assertError(VerifyEmailError.INVALID_TOKEN, harness.service.verifyEmail(originalToken))
            harness.service
                .verifyEmail(newToken)
                .fold(onSuccess = {}, onError = { fail("expected success but got $it") })
        }
    }

    @Test
    fun `resending verification within 60-second cooldown is rejected and succeeds once cooldown elapses`() {
        runBlocking {
            val harness = newHarness()
            val baseTime = Instant.parse("2026-03-01T00:00:00Z")
            harness.repository.databaseNow = baseTime
            harness.service.createUser(
                password = UUID.randomUUID().toString(),
                email = "cooldown@example.com",
                name = "Cooldown User",
                role = UserRole.BUYER,
            )
            val user = assertNotNull(harness.repository.findUser("cooldown@example.com"))

            harness.repository.databaseNow = baseTime.plusSeconds(VERIFICATION_RESEND_COOLDOWN_SECONDS - 1)
            val tooSoon = harness.service.resendVerificationEmail(user.id)
            assertError(VerifyEmailError.COOLDOWN_ACTIVE, tooSoon)
            assertEquals(1, harness.emailOutbox.verificationEmails.size)

            harness.repository.databaseNow = baseTime.plusSeconds(VERIFICATION_RESEND_COOLDOWN_SECONDS)
            val allowed = harness.service.resendVerificationEmail(user.id)
            allowed.fold(onSuccess = {}, onError = { fail("expected resend after cooldown to succeed, got $it") })
            assertEquals(2, harness.emailOutbox.verificationEmails.size)

            val immediatelyAgain = harness.service.resendVerificationEmail(user.id)
            assertError(VerifyEmailError.COOLDOWN_ACTIVE, immediatelyAgain)
        }
    }

    @Test
    fun `cancellation while queuing a verification resend propagates`() {
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "user@example.com",
                    password = "Str0ngPassphrase1",
                    verified = false,
                )
            harness.emailOutbox.failureToThrow = CancellationException("client disconnected")

            assertFailsWith<CancellationException> {
                harness.service.resendVerificationEmail(user.id)
            }
        }
    }

    @Test
    fun `a resend queues the replacement token for asynchronous delivery`() {
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "user@example.com",
                    password = "Str0ngPassphrase1",
                    verified = false,
                )
            val result = harness.service.resendVerificationEmail(user.id)

            result.fold(onSuccess = {}, onError = { fail("resend should remain successful: $it") })
            assertTrue(harness.repository.hasVerificationToken(user.id))
            assertEquals(
                user.id,
                harness.emailOutbox.pending
                    .single()
                    .userId,
            )
        }
    }
}
