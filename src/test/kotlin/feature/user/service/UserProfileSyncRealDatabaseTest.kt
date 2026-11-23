/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.user.RealUserServiceDatabaseTestSupport
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.model.ContactInfoError
import com.mozgobolt.feature.user.domain.model.User
import com.mozgobolt.feature.user.domain.model.UserContactInfo
import com.mozgobolt.feature.user.domain.model.UserContactInfoPatch
import com.mozgobolt.feature.user.domain.model.UserRole
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class UserProfileSyncRealDatabaseTest : RealUserServiceDatabaseTestSupport() {
    @Test
    fun `concurrent identical contact updates append only one profile event`() {
        skipIfNoDocker()

        val targetUserId = AtomicLong()
        val updateReadCount = AtomicInteger()
        val bothReadsReady = CompletableDeferred<Unit>()
        val delegate = UserRepositoryI()
        val coordinatedRepository =
            object : UserRepository by delegate {
                private suspend fun coordinateRead(userId: Long) {
                    if (userId != targetUserId.get()) return
                    if (updateReadCount.incrementAndGet() == 2) bothReadsReady.complete(Unit)
                    withTimeout(5_000) { bothReadsReady.await() }
                }

                override suspend fun findUserById(userId: Long): User? {
                    val user = delegate.findUserById(userId)
                    coordinateRead(userId)
                    return user
                }

                override suspend fun findUserByIdForUpdate(userId: Long): User? {
                    coordinateRead(userId)
                    return delegate.findUserByIdForUpdate(userId)
                }
            }

        withRealDatabase(userRepository = coordinatedRepository) { harness, _ ->
            val userId = createVendor(harness, "concurrent-profile-owner@example.test")
            targetUserId.set(userId)
            val patch =
                UserContactInfoPatch(
                    phoneNumber = PatchField.Value("+36301234567"),
                    phoneNumberVisible = PatchField.Value(true),
                    whatsappNumber = PatchField.Null,
                    whatsappVisible = PatchField.Value(false),
                    viberNumber = PatchField.Null,
                    viberVisible = PatchField.Value(false),
                    messengerUsername = PatchField.Null,
                    messengerVisible = PatchField.Value(false),
                )
            val expectedContactInfo =
                UserContactInfo(
                    phoneNumber = "+36301234567",
                    phoneNumberVisible = true,
                    whatsappNumber = null,
                    whatsappVisible = false,
                    viberNumber = null,
                    viberVisible = false,
                    messengerUsername = null,
                    messengerVisible = false,
                    version = 2L,
                )

            val results =
                coroutineScope {
                    listOf(
                        async(Dispatchers.IO) {
                            harness.service.updateContactInfo(userId, patch, expectedVersion = 1L)
                        },
                        async(Dispatchers.IO) {
                            harness.service.updateContactInfo(userId, patch, expectedVersion = 1L)
                        },
                    ).awaitAll()
                }

            val successes = results.filterIsInstance<AppResult.Success<UserContactInfo>>()
            val failures = results.filterIsInstance<AppResult.Error<ContactInfoError>>()
            assertEquals(1, successes.size, "expected exactly one concurrent update to win: $results")
            assertEquals(2L, successes.single().data.version)
            assertEquals(listOf(ContactInfoError.PRECONDITION_FAILED), failures.map { it.errorType })
            val profileEvents =
                harness.syncService
                    .changesSince(userId = userId, cursor = 0, limit = null)
                    .events
                    .filter { it.entityType == SyncEntityType.USER_PROFILE }

            assertEquals(1, profileEvents.size)
            assertEquals(expectedContactInfo, harness.service.findCurrentUser(userId)?.contactInfo)
        }
    }

    @Test
    fun `contact edits append a private profile event other devices can catch up from`() {
        skipIfNoDocker()

        withRealDatabase { harness, _ ->
            val userId = createVendor(harness, "profile-owner@example.test")
            val otherUserId = createVendor(harness, "profile-other@example.test")
            val patch =
                UserContactInfoPatch(
                    phoneNumber = PatchField.Value("+36301234567"),
                    phoneNumberVisible = PatchField.Value(true),
                )

            harness.service.updateContactInfo(userId = userId, patch = patch, expectedVersion = 1L).fold(
                onSuccess = {},
                onError = { fail("contact update failed: $it") },
            )

            val ownerEvents =
                harness.syncService
                    .changesSince(userId = userId, cursor = 0, limit = null)
                    .events
            val otherUserEvents =
                harness.syncService
                    .changesSince(userId = otherUserId, cursor = 0, limit = null)
                    .events
            assertEquals(1, ownerEvents.size)
            assertEquals(SyncEntityType.USER_PROFILE, ownerEvents.single().entityType)
            assertEquals(userId, ownerEvents.single().entityId)
            assertEquals(SyncOperation.UPSERT, ownerEvents.single().operation)
            assertTrue(otherUserEvents.isEmpty(), "profile sync must never fan out to another account")
        }
    }

    @Test
    fun `contact state and its profile event roll back together`() {
        skipIfNoDocker()

        withRealDatabase { harness, _ ->
            val userId = createVendor(harness, "rollback-owner@example.test")
            val patch =
                UserContactInfoPatch(
                    phoneNumber = PatchField.Value("+36301234567"),
                    phoneNumberVisible = PatchField.Value(true),
                )
            var rolledBack = false
            try {
                harness.tx.transactional {
                    harness.service
                        .updateContactInfo(userId = userId, patch = patch, expectedVersion = 1L)
                        .fold(
                            onSuccess = {},
                            onError = { fail("contact update failed: $it") },
                        )
                    error("force rollback after the profile update and sync insert")
                }
            } catch (failure: IllegalStateException) {
                assertEquals("force rollback after the profile update and sync insert", failure.message)
                rolledBack = true
            }

            assertTrue(rolledBack)
            val savedContactInfo = harness.service.findCurrentUser(userId)?.contactInfo
            assertNull(savedContactInfo?.phoneNumber)
            assertTrue(
                harness.syncService
                    .changesSince(userId = userId, cursor = 0, limit = null)
                    .events
                    .isEmpty(),
            )
        }
    }

    @Test
    fun `partial patch in PostgreSQL preserves omitted fields and clears explicit null strings`() {
        skipIfNoDocker()

        withRealDatabase { harness, _ ->
            val userId = createVendor(harness, "partial-patch@example.test")
            val v2 =
                harness.service
                    .updateContactInfo(
                        userId = userId,
                        patch =
                            UserContactInfoPatch(
                                phoneNumber = PatchField.Value("+36301234567"),
                                phoneNumberVisible = PatchField.Value(true),
                                whatsappNumber = PatchField.Value("+491701234567"),
                                whatsappVisible = PatchField.Value(true),
                            ),
                        expectedVersion = 1L,
                    ).fold(onSuccess = { it }, onError = { fail("initial update failed: $it") })

            val v3 =
                harness.service
                    .updateContactInfo(
                        userId = userId,
                        patch =
                            UserContactInfoPatch(
                                phoneNumber = PatchField.Value("06307654321"),
                                whatsappNumber = PatchField.Null,
                            ),
                        expectedVersion = v2.version,
                    ).fold(onSuccess = { it }, onError = { fail("partial patch failed: $it") })

            assertEquals("+36307654321", v3.phoneNumber)
            assertTrue(v3.phoneNumberVisible)
            assertNull(v3.whatsappNumber)
            assertTrue(v3.whatsappVisible)
            assertEquals(3L, v3.version)
            assertEquals(v3, harness.service.findCurrentUser(userId)?.contactInfo)
        }
    }

    private suspend fun createVendor(
        harness: Harness,
        email: String,
    ): Long {
        harness.service
            .createUser(
                password = "Str0ngPassphrase1",
                email = email,
                name = "Sync Test Vendor",
                role = UserRole.VENDOR,
            ).fold(
                onSuccess = {},
                onError = { fail("user registration failed: $it") },
            )
        return checkNotNull(harness.tx.transactional { harness.userRepository.findUser(email)?.id })
    }
}
