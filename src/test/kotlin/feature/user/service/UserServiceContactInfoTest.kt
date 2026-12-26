/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.user.domain.model.ContactInfoError
import com.mozgobolt.feature.user.domain.model.UserContactInfoPatch
import com.mozgobolt.feature.user.domain.model.UserRole
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

private val ALL_VISIBLE =
    UserContactInfoPatch(
        phoneNumber = PatchField.Value("+36301234567"),
        phoneNumberVisible = PatchField.Value(true),
        whatsappNumber = PatchField.Value("+491701234567"),
        whatsappVisible = PatchField.Value(true),
        viberNumber = PatchField.Value("+491701234567"),
        viberVisible = PatchField.Value(true),
        messengerUsername = PatchField.Value("driver.mozgobolt"),
        messengerVisible = PatchField.Value(true),
    )

class UserServiceContactInfoTest {
    @Test
    fun `updating contact info for a missing user returns not found`() =
        runBlocking {
            val harness = newHarness()

            val result =
                harness.service.updateContactInfo(
                    userId = 999,
                    patch = ALL_VISIBLE,
                    expectedVersion = 1L,
                )

            result.fold(
                onSuccess = { fail("expected USER_NOT_FOUND but got success") },
                onError = { error -> assertEquals(ContactInfoError.USER_NOT_FOUND, error) },
            )
        }

    @Test
    fun `update persists a normalized value and it shows up for a buyer`() =
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser("driver@example.com", "pw", role = UserRole.VENDOR)

            val updated =
                harness.service.updateContactInfo(user.id, ALL_VISIBLE, expectedVersion = 1L).fold(
                    onSuccess = { it },
                    onError = { fail("expected success but got $it") },
                )

            assertEquals(2L, updated.version)
            val contactInfo = harness.service.findContactInfo(user.id)
            assertEquals("+36301234567", contactInfo?.phoneNumber)
            assertEquals("+491701234567", contactInfo?.whatsappNumber)
            assertEquals("driver.mozgobolt", contactInfo?.messengerUsername)
        }

    @Test
    fun `contact changes create one private profile sync event and identical saves create none`() =
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser("driver@example.com", "pw", role = UserRole.VENDOR)
            val unrelatedUser =
                harness.repository.seedVerifiedUser("other@example.com", "pw", role = UserRole.VENDOR)

            val first =
                harness.service.updateContactInfo(user.id, ALL_VISIBLE, expectedVersion = 1L).fold(
                    onSuccess = { it },
                    onError = { fail("expected success but got $it") },
                )
            harness.service.updateContactInfo(user.id, ALL_VISIBLE, expectedVersion = first.version).fold(
                onSuccess = { assertEquals(2L, it.version) },
                onError = { fail("expected unchanged save to succeed but got $it") },
            )

            assertEquals(1, harness.syncService.recorded.size)
            val event = harness.syncService.recorded.single()
            assertEquals(user.id, event.userId)
            assertEquals(SyncEntityType.USER_PROFILE, event.entityType)
            assertEquals(user.id, event.entityId)
            assertEquals(SyncOperation.UPSERT, event.operation)
            assertTrue(harness.syncService.recorded.none { it.userId == unrelatedUser.id })
        }

    @Test
    fun `stale version is rejected with PRECONDITION_FAILED and emits no sync event`() =
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser("driver@example.com", "pw", role = UserRole.VENDOR)
            harness.service.updateContactInfo(user.id, ALL_VISIBLE, expectedVersion = 1L).fold(
                onSuccess = {},
                onError = { fail("expected success but got $it") },
            )
            harness.syncService.recorded.clear()

            val staleResult =
                harness.service.updateContactInfo(
                    userId = user.id,
                    patch = UserContactInfoPatch(phoneNumber = PatchField.Null),
                    expectedVersion = 1L,
                )

            staleResult.fold(
                onSuccess = { fail("expected PRECONDITION_FAILED") },
                onError = { assertEquals(ContactInfoError.PRECONDITION_FAILED, it) },
            )
            assertTrue(harness.syncService.recorded.isEmpty())
        }

    @Test
    fun `setting a value to null removes it`() =
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser("driver@example.com", "pw", role = UserRole.VENDOR)
            val first =
                harness.service.updateContactInfo(user.id, ALL_VISIBLE, expectedVersion = 1L).fold(
                    onSuccess = { it },
                    onError = { fail("expected success: $it") },
                )

            harness.service.updateContactInfo(
                user.id,
                UserContactInfoPatch(phoneNumber = PatchField.Null),
                first.version,
            )

            val visible = harness.service.findContactInfo(user.id)
            assertNull(visible?.phoneNumber)
            assertEquals("+491701234567", visible?.whatsappNumber)
            assertEquals("+491701234567", visible?.viberNumber)
            assertEquals("driver.mozgobolt", visible?.messengerUsername)
        }

    @Test
    fun `omitted fields preserve existing values and visibility booleans`() =
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "driver-partial@example.com",
                    password = UUID.randomUUID().toString(),
                    role = UserRole.VENDOR,
                )
            val initial =
                harness.service.updateContactInfo(user.id, ALL_VISIBLE, expectedVersion = 1L).fold(
                    onSuccess = { it },
                    onError = { fail("expected success: $it") },
                )

            val patched =
                harness.service
                    .updateContactInfo(
                        userId = user.id,
                        patch = UserContactInfoPatch(phoneNumber = PatchField.Value("06309998877")),
                        expectedVersion = initial.version,
                    ).fold(onSuccess = { it }, onError = { fail("expected success: $it") })

            assertEquals("+36309998877", patched.phoneNumber)
            assertTrue(patched.phoneNumberVisible)
            assertEquals("+491701234567", patched.whatsappNumber)
            assertTrue(patched.whatsappVisible)
            assertEquals("+491701234567", patched.viberNumber)
            assertTrue(patched.viberVisible)
            assertEquals("driver.mozgobolt", patched.messengerUsername)
            assertTrue(patched.messengerVisible)
            assertEquals(initial.version + 1L, patched.version)
        }

    @Test
    fun `empty patch preserves version and emits no sync event`() =
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "driver-noop@example.com",
                    password = UUID.randomUUID().toString(),
                    role = UserRole.VENDOR,
                )
            val initial =
                harness.service.updateContactInfo(user.id, ALL_VISIBLE, expectedVersion = 1L).fold(
                    onSuccess = { it },
                    onError = { fail("expected success: $it") },
                )
            harness.syncService.recorded.clear()

            val result =
                harness.service
                    .updateContactInfo(user.id, UserContactInfoPatch(), expectedVersion = initial.version)
                    .fold(onSuccess = { it }, onError = { fail("expected success: $it") })

            assertEquals(initial, result)
            assertTrue(harness.syncService.recorded.isEmpty())
        }

    @Test
    fun `PatchField Null on visibility boolean is rejected defensively`() =
        runBlocking {
            val harness = newHarness()
            val user =
                harness.repository.seedVerifiedUser(
                    email = "driver-null-vis@example.com",
                    password = UUID.randomUUID().toString(),
                    role = UserRole.VENDOR,
                )

            val result =
                harness.service.updateContactInfo(
                    userId = user.id,
                    patch = UserContactInfoPatch(phoneNumberVisible = PatchField.Null),
                    expectedVersion = 1L,
                )

            result.fold(
                onSuccess = { fail("expected INVALID_CONTACT_INFO") },
                onError = { assertEquals(ContactInfoError.INVALID_CONTACT_INFO, it) },
            )
        }

    @Test
    fun `hiding a value keeps it stored but excludes it from what a buyer sees, and it round-trips back`() =
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser("driver@example.com", "pw", role = UserRole.VENDOR)
            val v2 =
                harness.service.updateContactInfo(user.id, ALL_VISIBLE, expectedVersion = 1L).fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )

            val v3 =
                harness.service
                    .updateContactInfo(
                        user.id,
                        UserContactInfoPatch(whatsappVisible = PatchField.Value(false)),
                        v2.version,
                    ).fold(onSuccess = { it }, onError = { fail("$it") })
            assertNull(harness.service.findContactInfo(user.id)?.whatsappNumber)

            harness.service.updateContactInfo(
                user.id,
                UserContactInfoPatch(whatsappVisible = PatchField.Value(true)),
                v3.version,
            )
            assertEquals("+491701234567", harness.service.findContactInfo(user.id)?.whatsappNumber)
        }

    @Test
    fun `a null value is never shown regardless of its visibility flag`() =
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser("driver@example.com", "pw", role = UserRole.VENDOR)

            harness.service.updateContactInfo(
                user.id,
                ALL_VISIBLE.copy(viberNumber = PatchField.Null, viberVisible = PatchField.Value(true)),
                1L,
            )

            assertNull(harness.service.findContactInfo(user.id)?.viberNumber)
        }

    @Test
    fun `an invalid phone number is rejected and nothing is persisted`() =
        runBlocking {
            val harness = newHarness()
            val user = harness.repository.seedVerifiedUser("driver@example.com", "pw", role = UserRole.VENDOR)

            val result =
                harness.service.updateContactInfo(
                    user.id,
                    ALL_VISIBLE.copy(phoneNumber = PatchField.Value("not-a-number")),
                    1L,
                )

            result.fold(
                onSuccess = { fail("expected an error but got success") },
                onError = { error -> assertEquals(ContactInfoError.INVALID_PHONE_NUMBER, error) },
            )
            assertNull(harness.service.findContactInfo(user.id)?.phoneNumber)
        }

    @Test
    fun `invalid WhatsApp Viber and Messenger values are rejected without partial updates`() =
        runBlocking {
            val invalidInputs =
                listOf(
                    ALL_VISIBLE.copy(whatsappNumber = PatchField.Value("not-a-phone-number")) to
                        ContactInfoError.INVALID_WHATSAPP_NUMBER,
                    ALL_VISIBLE.copy(viberNumber = PatchField.Value("not-a-phone-number")) to
                        ContactInfoError.INVALID_VIBER_NUMBER,
                    ALL_VISIBLE.copy(messengerUsername = PatchField.Value("driver name!")) to
                        ContactInfoError.INVALID_MESSENGER_USERNAME,
                )

            invalidInputs.forEachIndexed { index, (contactInfo, expectedError) ->
                val harness = newHarness()
                val user =
                    harness.repository.seedVerifiedUser(
                        email = "invalid-contact-$index@example.com",
                        password = "pw",
                        role = UserRole.VENDOR,
                    )

                val result = harness.service.updateContactInfo(user.id, contactInfo, expectedVersion = 1L)

                result.fold(
                    onSuccess = { fail("expected $expectedError but got success") },
                    onError = { actual -> assertEquals(expectedError, actual) },
                )
                assertNull(harness.service.findContactInfo(user.id)?.phoneNumber)
                assertNull(harness.service.findContactInfo(user.id)?.whatsappNumber)
                assertNull(harness.service.findContactInfo(user.id)?.viberNumber)
                assertNull(harness.service.findContactInfo(user.id)?.messengerUsername)
            }
        }

    @Test
    fun `findContactInfosByIds short-circuits empty input and returns visibility-filtered entries`() =
        runBlocking {
            val harness = newHarness()
            assertEquals(emptyMap(), harness.service.findContactInfosByIds(emptyList()))

            val visibleDriver =
                harness.repository.seedVerifiedUser(
                    email = "driver-visible@example.com",
                    password = UUID.randomUUID().toString(),
                    role = UserRole.VENDOR,
                )
            val hiddenDriver =
                harness.repository.seedVerifiedUser(
                    email = "driver-hidden@example.com",
                    password = UUID.randomUUID().toString(),
                    role = UserRole.VENDOR,
                )
            harness.service
                .updateContactInfo(visibleDriver.id, ALL_VISIBLE, expectedVersion = 1L)
                .fold(onSuccess = {}, onError = { fail("expected success: $it") })
            harness.service
                .updateContactInfo(
                    hiddenDriver.id,
                    ALL_VISIBLE.copy(
                        phoneNumberVisible = PatchField.Value(false),
                        whatsappVisible = PatchField.Value(false),
                    ),
                    expectedVersion = 1L,
                ).fold(onSuccess = {}, onError = { fail("expected success: $it") })

            val found = harness.service.findContactInfosByIds(listOf(visibleDriver.id, hiddenDriver.id, 9_999L))

            assertEquals(setOf(visibleDriver.id, hiddenDriver.id), found.keys)
            assertEquals("+36301234567", found[visibleDriver.id]?.phoneNumber)
            assertEquals("+491701234567", found[visibleDriver.id]?.whatsappNumber)
            assertNull(found[hiddenDriver.id]?.phoneNumber)
            assertNull(found[hiddenDriver.id]?.whatsappNumber)
            assertEquals("+491701234567", found[hiddenDriver.id]?.viberNumber)
        }
}
