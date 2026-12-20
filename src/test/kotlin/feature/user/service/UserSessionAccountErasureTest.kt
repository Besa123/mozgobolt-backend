/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.data.idempotency.userPrincipalScope
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.feature.user.domain.model.AccountDeletionError
import com.mozgobolt.feature.user.domain.model.UserRole
import kotlinx.coroutines.test.runTest
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class UserSessionAccountErasureTest {
    @Test
    fun `userPrincipalScope uses canonical user prefix`() {
        assertEquals("user:42", userPrincipalScope(42L))
    }

    @Test
    fun `deleteAccount erases idempotency keys atomically when user deletion succeeds`() =
        runTest {
            val harness = newHarness()
            val runtimePassword = UUID.randomUUID().toString()
            val created =
                requireNotNull(
                    harness.repository.createUser(
                        email = "erase-test@example.invalid",
                        password = harness.passwordService.hashPassword(runtimePassword),
                        name = "Test User",
                        role = UserRole.BUYER,
                        phoneNumber = null,
                        whatsappNumber = null,
                        viberNumber = null,
                        messengerUsername = null,
                    ),
                )
            val erasedUserIds = mutableListOf<Long>()
            val sessionService =
                UserSessionServiceI(
                    userRepository = harness.repository,
                    passwordService = harness.passwordService,
                    vehicleAssignmentSessionTerminator = harness.assignmentTerminator,
                    accountDeletionSyncChangePlanner = { emptyList() },
                    syncService = harness.syncService,
                    tx = NoopTransactionalRunner(),
                    idempotencyEraser = { userId ->
                        erasedUserIds.add(userId)
                    },
                )

            val result = sessionService.deleteAccount(created.id, runtimePassword)

            assertIs<AppResult.Success<Unit>>(result)
            assertEquals(listOf(created.id), erasedUserIds)
        }

    @Test
    fun `deleteAccount does not erase idempotency keys when credentials are invalid`() =
        runTest {
            val harness = newHarness()
            val runtimePassword = UUID.randomUUID().toString()
            val wrongPassword = UUID.randomUUID().toString()
            val created =
                requireNotNull(
                    harness.repository.createUser(
                        email = "wrong-pw@example.invalid",
                        password = harness.passwordService.hashPassword(runtimePassword),
                        name = "Test User",
                        role = UserRole.BUYER,
                        phoneNumber = null,
                        whatsappNumber = null,
                        viberNumber = null,
                        messengerUsername = null,
                    ),
                )
            val erasedUserIds = mutableListOf<Long>()
            val sessionService =
                UserSessionServiceI(
                    userRepository = harness.repository,
                    passwordService = harness.passwordService,
                    vehicleAssignmentSessionTerminator = harness.assignmentTerminator,
                    accountDeletionSyncChangePlanner = { emptyList() },
                    syncService = harness.syncService,
                    tx = NoopTransactionalRunner(),
                    idempotencyEraser = { userId ->
                        erasedUserIds.add(userId)
                    },
                )

            val result = sessionService.deleteAccount(created.id, wrongPassword)

            assertEquals(AppResult.Error(AccountDeletionError.INVALID_CREDENTIALS), result)
            assertEquals(emptyList(), erasedUserIds)
        }
}
