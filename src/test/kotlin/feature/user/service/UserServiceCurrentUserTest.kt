/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.feature.user.domain.model.CurrentUserProfile
import com.mozgobolt.feature.user.domain.model.UserContactInfo
import com.mozgobolt.feature.user.domain.model.UserRole
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UserServiceCurrentUserTest {
    @Test
    fun `find current user returns only current account fields including verification state`() =
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "vendor@example.com",
                    password = "unused",
                    verified = false,
                    role = UserRole.VENDOR,
                )
            val contactInfo =
                UserContactInfo(
                    phoneNumber = "+36301234567",
                    phoneNumberVisible = false,
                    whatsappNumber = "+491701234567",
                    whatsappVisible = true,
                    viberNumber = null,
                    viberVisible = false,
                    messengerUsername = "vendor.driver",
                    messengerVisible = true,
                )
            harness.repository.updateContactInfo(user.id, contactInfo, expectedVersion = 1L)

            assertEquals(
                CurrentUserProfile(
                    id = user.id,
                    email = user.email,
                    name = user.name,
                    role = UserRole.VENDOR,
                    emailVerified = false,
                    contactInfo = contactInfo.copy(version = 2L),
                    version = 2L,
                ),
                harness.service.findCurrentUser(user.id),
            )
        }

    @Test
    fun `find current user returns null for an unknown id`() =
        runBlocking {
            val harness = newHarness()

            assertNull(harness.service.findCurrentUser(999))
        }

    @Test
    fun `verifying email bumps current user version from 1 to 2`() =
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "verify-bump@example.com",
                    password = UUID.randomUUID().toString(),
                    verified = false,
                    role = UserRole.BUYER,
                )
            val rawToken = UUID.randomUUID().toString()
            harness.repository.createVerificationToken(
                userId = user.id,
                token = harness.tokenManager.hashTokenForStorage(rawToken),
                expiresAt = Instant.now().plusSeconds(3600),
            )
            assertEquals(1L, harness.service.findCurrentUser(user.id)?.version)

            harness.service.verifyEmail(rawToken).fold(
                onSuccess = {},
                onError = { error("expected email verification to succeed, got $it") },
            )

            val updated = harness.service.findCurrentUser(user.id)
            assertEquals(true, updated?.emailVerified)
            assertEquals(2L, updated?.version)
        }
}
