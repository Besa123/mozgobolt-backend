/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.feature.deviceInstallation.domain.FakeDeviceInstallationRepository
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.user.domain.model.AccountDeletionError
import com.mozgobolt.feature.user.domain.model.RefreshError
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

class UserServiceLogoutTest {
    @Test
    fun `logging out another login session does not end the starter session shift`() {
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "user@example.com",
                    password = UUID.randomUUID().toString(),
                )
            val assignment =
                VehicleAssignment(
                    id = 12,
                    vehicleId = 4,
                    vendorUserId = user.id,
                    startedAt = java.time.Instant.parse("2026-01-01T00:00:00Z"),
                    sessionFamilyId = "starter-session",
                )
            harness.assignmentTerminator.activeAssignment = assignment

            harness.sessionService.logoutUser(user.id, familyId = "other-device-session")

            assertEquals(assignment, harness.assignmentTerminator.activeAssignment)
            assertEquals(emptyList(), harness.assignmentTerminator.notifiedAssignments)
        }
    }

    @Test
    fun `logging out the shift starter ends that session shift`() {
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "user@example.com",
                    password = UUID.randomUUID().toString(),
                )
            val assignment =
                VehicleAssignment(
                    id = 12,
                    vehicleId = 4,
                    vendorUserId = user.id,
                    startedAt = java.time.Instant.parse("2026-01-01T00:00:00Z"),
                    sessionFamilyId = "starter-session",
                )
            harness.assignmentTerminator.activeAssignment = assignment

            harness.sessionService.logoutUser(user.id, familyId = "starter-session")

            assertNull(harness.assignmentTerminator.activeAssignment)
            assertEquals(listOf(assignment), harness.assignmentTerminator.notifiedAssignments)
        }
    }

    @Test
    fun `logging out revokes only the presented refresh token`() {
        runBlocking {
            val harness = newHarness()
            val password = UUID.randomUUID().toString()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "user@example.com",
                    password = password,
                )
            val signIn =
                harness.service
                    .signInUser(password = password, email = "user@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val familyId = checkNotNull(harness.tokenManager.lastGeneratedAccessFamilyId)

            harness.sessionService.logoutUser(userId = user.id, familyId = familyId)
            assertEquals(listOf(user.id), harness.assignmentTerminator.endedForUsers)

            val result = harness.service.refreshToken(signIn.refreshToken)
            assertError(RefreshError.TOKEN_REUSE_DETECTED, result)
        }
    }

    @Test
    fun `logging out with an unknown refresh token does not throw`() {
        runBlocking {
            val harness = newHarness()

            harness.sessionService.logoutUser(userId = 1, familyId = "unknown-family")

            assertEquals(emptyList(), harness.assignmentTerminator.endedForUsers)
            assertEquals(emptyList(), harness.assignmentTerminator.notifiedAssignments)
        }
    }

    @Test
    fun `logging out of all sessions revokes every refresh token for that user`() {
        runBlocking {
            val harness = newHarness()
            val password = UUID.randomUUID().toString()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "user@example.com",
                    password = password,
                )
            val sessionA =
                harness.service
                    .signInUser(password = password, email = "user@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val sessionB =
                harness.service
                    .signInUser(password = password, email = "user@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })

            harness.sessionService.logoutAllSessions(user.id)
            assertEquals(listOf(user.id), harness.assignmentTerminator.endedForUsers)

            assertError(RefreshError.TOKEN_REUSE_DETECTED, harness.service.refreshToken(sessionA.refreshToken))
            assertError(RefreshError.TOKEN_REUSE_DETECTED, harness.service.refreshToken(sessionB.refreshToken))
        }
    }

    @Test
    fun `findRefreshTokenFamilyId resolves own family even after logout and rejects cross-user tokens`() {
        runBlocking {
            val harness = newHarness()
            val password = UUID.randomUUID().toString()
            val userA = harness.repository.seedVerifiedUser(email = "a@example.com", password = password)
            val userB = harness.repository.seedVerifiedUser(email = "b@example.com", password = password)

            val sessionA1 =
                harness.service
                    .signInUser(password = password, email = "a@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val familyA1 = checkNotNull(harness.tokenManager.lastGeneratedAccessFamilyId)
            val sessionA2 =
                harness.service
                    .signInUser(password = password, email = "a@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val familyA2 = checkNotNull(harness.tokenManager.lastGeneratedAccessFamilyId)
            val sessionB =
                harness.service
                    .signInUser(password = password, email = "b@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })

            harness.sessionService.logoutUser(userId = userA.id, familyId = familyA1)

            assertEquals(familyA1, harness.sessionService.findRefreshTokenFamilyId(userA.id, sessionA1.refreshToken))
            assertEquals(familyA2, harness.sessionService.findRefreshTokenFamilyId(userA.id, sessionA2.refreshToken))
            assertNull(harness.sessionService.findRefreshTokenFamilyId(userA.id, sessionB.refreshToken))
            assertNull(harness.sessionService.findRefreshTokenFamilyId(userA.id, "rt-${UUID.randomUUID()}"))
            assertNull(harness.sessionService.findRefreshTokenFamilyId(userB.id, sessionA2.refreshToken))
        }
    }

    @Test
    fun `deleting an account verifies the current password revokes sessions and clears the active vehicle`() {
        runBlocking {
            val harness = newHarness()
            val password = UUID.randomUUID().toString()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "user@example.com",
                    password = password,
                )
            val session =
                harness.service
                    .signInUser(password = password, email = "user@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val assignment =
                VehicleAssignment(
                    id = 12,
                    vehicleId = 4,
                    vendorUserId = user.id,
                    startedAt = java.time.Instant.parse("2026-01-01T00:00:00Z"),
                )
            harness.assignmentTerminator.activeAssignment = assignment

            val result = harness.sessionService.deleteAccount(user.id, password)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertNull(harness.repository.findUserById(user.id))
            assertEquals(listOf(assignment), harness.assignmentTerminator.notifiedAssignments)
            assertError(RefreshError.INVALID_CREDENTIALS, harness.service.refreshToken(session.refreshToken))
        }
    }

    @Test
    fun `deleting an account with the wrong password records a failed attempt without deleting the account`() {
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "user@example.com",
                    password = UUID.randomUUID().toString(),
                )
            val assignment =
                VehicleAssignment(
                    id = 12,
                    vehicleId = 4,
                    vendorUserId = user.id,
                    startedAt = java.time.Instant.parse("2026-01-01T00:00:00Z"),
                )
            harness.assignmentTerminator.activeAssignment = assignment

            val result = harness.sessionService.deleteAccount(user.id, "wrong password")

            assertError(com.mozgobolt.feature.user.domain.model.AccountDeletionError.INVALID_CREDENTIALS, result)
            assertEquals(user.copy(failedLoginAttempts = 1), harness.repository.findUserById(user.id))
            assertEquals(emptyList(), harness.assignmentTerminator.notifiedAssignments)
        }
    }

    @Test
    fun `deleting an account fails if its password changes after verification`() {
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "user@example.com",
                    password = UUID.randomUUID().toString(),
                )
            val passwordService =
                object : PasswordService {
                    override suspend fun hashPassword(password: String): String = "hashed:$password"

                    override suspend fun verifyPassword(
                        password: String,
                        hash: String,
                    ): Boolean {
                        harness.repository.updatePassword(user.id, "hashed:changed")
                        return true
                    }
                }
            val sessionService =
                testUserSessionService(
                    userRepository = harness.repository,
                    passwordService = passwordService,
                    vehicleAssignmentSessionTerminator = harness.assignmentTerminator,
                    accountDeletionSyncChangePlanner = { emptyList() },
                    syncService = harness.syncService,
                    tx = NoopTransactionalRunner(),
                )

            val result = sessionService.deleteAccount(user.id, UUID.randomUUID().toString())

            assertError(AccountDeletionError.INVALID_CREDENTIALS, result)
            assertEquals("hashed:changed", harness.repository.findUserById(user.id)?.passwordHash)
        }
    }

    @Test
    fun `logging out of all sessions removes all device installations for that user`() {
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "user@example.com",
                    password = UUID.randomUUID().toString(),
                )
            val deviceInstallationRepository = FakeDeviceInstallationRepository()
            deviceInstallationRepository.seed(user.id, "device-1", DevicePlatform.ANDROID)
            deviceInstallationRepository.seed(user.id, "device-2", DevicePlatform.IOS)
            deviceInstallationRepository.seed(user.id + 1, "other-user-device", DevicePlatform.ANDROID)
            val sessionService =
                testUserSessionService(
                    userRepository = harness.repository,
                    passwordService = harness.passwordService,
                    vehicleAssignmentSessionTerminator = harness.assignmentTerminator,
                    accountDeletionSyncChangePlanner = { emptyList() },
                    syncService = harness.syncService,
                    tx = NoopTransactionalRunner(),
                    deviceInstallationRepository = deviceInstallationRepository,
                )

            sessionService.logoutAllSessions(user.id)

            assertEquals(emptyList(), deviceInstallationRepository.findAllForUser(user.id))
            assertEquals(1, deviceInstallationRepository.findAllForUser(user.id + 1).size)
        }
    }

    @Test
    fun `refresh token reuse terminates the active vendor assignment for that session family`() {
        runBlocking {
            val harness = newHarness()
            val start = Instant.parse("2026-01-01T00:00:00Z")
            harness.repository.databaseNow = start
            val password = UUID.randomUUID().toString()
            val user = harness.repository.seedVerifiedUser(email = "vendor@example.com", password = password)
            val signIn =
                harness.service
                    .signInUser(password = password, email = "vendor@example.com")
                    .fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            val familyId = checkNotNull(harness.tokenManager.lastGeneratedAccessFamilyId)
            val assignment =
                VehicleAssignment(
                    id = 33,
                    vehicleId = 9,
                    vendorUserId = user.id,
                    startedAt = start,
                    sessionFamilyId = familyId,
                )
            harness.assignmentTerminator.activeAssignment = assignment
            harness.service.refreshToken(signIn.refreshToken).fold(onSuccess = {}, onError = { fail("$it") })

            harness.repository.databaseNow = start.plusSeconds(6)
            val reuseResult = harness.service.refreshToken(signIn.refreshToken)

            assertError(RefreshError.TOKEN_REUSE_DETECTED, reuseResult)
            assertNull(harness.assignmentTerminator.activeAssignment)
            assertEquals(listOf(assignment), harness.assignmentTerminator.notifiedAssignments)
        }
    }
}
