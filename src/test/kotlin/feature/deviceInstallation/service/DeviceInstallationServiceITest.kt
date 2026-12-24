/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.service

import com.mozgobolt.core.data.push.FakePushNotificationSender
import com.mozgobolt.core.data.push.InvalidPushTargetException
import com.mozgobolt.core.data.push.TransientPushDeliveryException
import com.mozgobolt.core.database.TransactionOutcome
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.push.PushNotificationSender
import com.mozgobolt.core.resilience.PUSH_MAX_CONCURRENT_CALLS
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationRepository
import com.mozgobolt.feature.deviceInstallation.domain.FakeDeviceInstallationRepository
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallation
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationConstraints
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationDeliveryException
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationError
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

class DeviceInstallationServiceITest {
    private class Fixture {
        val repository = FakeDeviceInstallationRepository()
        val pushSender = FakePushNotificationSender()
        val service = DeviceInstallationServiceI(repository, NoopTransactionalRunner(), pushSender)
    }

    private class CountingTransactionalRunner : TransactionalRunner {
        private val delegate = NoopTransactionalRunner()

        var transactionCount = 0
            private set

        fun reset() {
            transactionCount = 0
        }

        override suspend fun <T> transactional(block: suspend () -> T): T {
            transactionCount++
            return delegate.transactional(block)
        }

        override suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T {
            transactionCount++
            return delegate.transactionalWithOutcome(block)
        }
    }

    @Test
    fun `registering a new installation creates a row owned by that user`() {
        runBlocking {
            val fx = Fixture()

            val registered =
                assertIs<AppResult.Success<DeviceInstallation>>(
                    fx.service.registerInstallation(
                        userId = 1,
                        installationId = "device-a",
                        platform = DevicePlatform.ANDROID,
                    ),
                ).data

            assertEquals(1L, registered.userId)
            assertEquals("device-a", registered.installationId)
            assertEquals(DevicePlatform.ANDROID, registered.platform)
            assertEquals(1L, registered.registrationVersion)
            assertEquals(1, fx.repository.findAllForUser(1).size)
        }
    }

    @Test
    fun `re-registering the same installation id for the same user does not create a duplicate row`() {
        runBlocking {
            val fx = Fixture()
            fx.service.registerInstallation(userId = 1, installationId = "device-a", platform = DevicePlatform.ANDROID)

            fx.service.registerInstallation(userId = 1, installationId = "device-a", platform = DevicePlatform.ANDROID)

            assertEquals(1, fx.repository.findAllForUser(1).size, "re-registering must be a no-op, not a duplicate")
        }
    }

    @Test
    fun `registering a second, different installation id for the same user keeps both`() {
        runBlocking {
            val fx = Fixture()
            fx.service.registerInstallation(userId = 1, installationId = "device-a", platform = DevicePlatform.ANDROID)

            fx.service.registerInstallation(userId = 1, installationId = "device-b", platform = DevicePlatform.ANDROID)

            assertEquals(2, fx.repository.findAllForUser(1).size)
        }
    }

    @Test
    fun `re-registering an existing installation id under a different platform updates the platform`() {
        runBlocking {
            val fx = Fixture()
            fx.service.registerInstallation(userId = 1, installationId = "device-a", platform = DevicePlatform.ANDROID)

            val updated =
                assertIs<AppResult.Success<DeviceInstallation>>(
                    fx.service.registerInstallation(
                        userId = 1,
                        installationId = "device-a",
                        platform = DevicePlatform.IOS,
                    ),
                ).data

            assertEquals(DevicePlatform.IOS, updated.platform)
            assertEquals(2L, updated.registrationVersion)
            assertEquals(1, fx.repository.findAllForUser(1).size)
        }
    }

    @Test
    fun `registering an installation already owned by another user is rejected with conflict`() {
        runBlocking {
            val fx = Fixture()
            val original =
                assertIs<AppResult.Success<DeviceInstallation>>(
                    fx.service.registerInstallation(
                        userId = 1,
                        installationId = "shared-device",
                        platform = DevicePlatform.ANDROID,
                    ),
                ).data

            val hijackAttempt =
                fx.service.registerInstallation(
                    userId = 2,
                    installationId = "shared-device",
                    platform = DevicePlatform.IOS,
                )
            val otherUserUnregister =
                fx.service.unregisterInstallation(userId = 2, installationId = "shared-device")

            assertEquals(AppResult.Error(DeviceInstallationError.INSTALLATION_OWNED_BY_ANOTHER_USER), hijackAttempt)
            assertEquals(listOf(original), fx.repository.findAllForUser(1))
            assertTrue(fx.repository.findAllForUser(2).isEmpty())
            otherUserUnregister.fold(
                onSuccess = { fail("a non-owner must not unregister another user's installation") },
                onError = { assertEquals(DeviceInstallationError.NOT_FOUND, it) },
            )
        }
    }

    @Test
    fun `registering more than MAX_INSTALLATIONS_PER_USER evicts the oldest installation`() {
        runBlocking {
            val fx = Fixture()
            val baseTime = Instant.parse("2026-06-01T10:00:00Z")
            val seeded =
                (1..DeviceInstallationConstraints.MAX_INSTALLATIONS_PER_USER).map { idx ->
                    fx.repository.seed(
                        userId = 1,
                        installationId = "device-$idx",
                        updatedAt = baseTime.plusSeconds(idx.toLong()),
                    )
                }

            val registered =
                assertIs<AppResult.Success<DeviceInstallation>>(
                    fx.service.registerInstallation(
                        userId = 1,
                        installationId = "device-newest",
                        platform = DevicePlatform.IOS,
                    ),
                ).data

            val remaining =
                fx.repository
                    .findAllForUser(1)
                    .map { it.installationId }
                    .toSet()
            assertEquals(DeviceInstallationConstraints.MAX_INSTALLATIONS_PER_USER, remaining.size)
            assertTrue(seeded.first().installationId !in remaining)
            assertTrue(registered.installationId in remaining)
        }
    }

    @Test
    fun `unregistering an owned installation succeeds`() {
        runBlocking {
            val fx = Fixture()
            fx.service.registerInstallation(userId = 1, installationId = "device-a", platform = DevicePlatform.ANDROID)

            val result = fx.service.unregisterInstallation(userId = 1, installationId = "device-a")

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(0, fx.repository.findAllForUser(1).size)
        }
    }

    @Test
    fun `unregistering an installation id that does not exist is rejected as not found`() {
        runBlocking {
            val fx = Fixture()

            val result = fx.service.unregisterInstallation(userId = 1, installationId = "does-not-exist")

            result.fold(onSuccess = { fail("expected NOT_FOUND but got success") }, onError = {
                assertEquals(DeviceInstallationError.NOT_FOUND, it)
            })
        }
    }

    @Test
    fun `unregistering someone else's installation is rejected as not found, not forbidden`() {
        runBlocking {
            val fx = Fixture()
            fx.service.registerInstallation(userId = 1, installationId = "device-a", platform = DevicePlatform.ANDROID)

            val result = fx.service.unregisterInstallation(userId = 2, installationId = "device-a")

            result.fold(onSuccess = { fail("expected NOT_FOUND but got success") }, onError = {
                assertEquals(DeviceInstallationError.NOT_FOUND, it)
            })
            assertEquals(
                1,
                fx.repository.findAllForUser(1).size,
                "the owner's installation must survive someone else's attempt",
            )
        }
    }

    @Test
    fun `unregistering an owned installation by id succeeds`() {
        runBlocking {
            val fx = Fixture()
            val installationId =
                java.util.UUID
                    .randomUUID()
                    .toString()
            val registered =
                assertIs<AppResult.Success<DeviceInstallation>>(
                    fx.service.registerInstallation(
                        userId = 1,
                        installationId = installationId,
                        platform = DevicePlatform.ANDROID,
                    ),
                ).data

            val result = fx.service.unregisterInstallationById(userId = 1, id = registered.id)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(0, fx.repository.findAllForUser(1).size)
        }
    }

    @Test
    fun `unregistering an installation by missing id is rejected as not found`() {
        runBlocking {
            val fx = Fixture()

            val result = fx.service.unregisterInstallationById(userId = 1, id = 999L)

            result.fold(
                onSuccess = { fail("expected NOT_FOUND but got success") },
                onError = { assertEquals(DeviceInstallationError.NOT_FOUND, it) },
            )
        }
    }

    @Test
    fun `unregistering someone else's installation by id is rejected as not found`() {
        runBlocking {
            val fx = Fixture()
            val installationId =
                java.util.UUID
                    .randomUUID()
                    .toString()
            val registered =
                assertIs<AppResult.Success<DeviceInstallation>>(
                    fx.service.registerInstallation(
                        userId = 1,
                        installationId = installationId,
                        platform = DevicePlatform.ANDROID,
                    ),
                ).data

            val result = fx.service.unregisterInstallationById(userId = 2, id = registered.id)

            result.fold(
                onSuccess = { fail("expected NOT_FOUND but got success") },
                onError = { assertEquals(DeviceInstallationError.NOT_FOUND, it) },
            )
            assertEquals(
                1,
                fx.repository.findAllForUser(1).size,
                "the owner's installation must survive someone else's attempt",
            )
        }
    }

    @Test
    fun `sendPush delivers to every installation independently, even when one fails`() {
        runBlocking {
            val fx = Fixture()
            fx.service.registerInstallation(userId = 1, installationId = "good-a", platform = DevicePlatform.ANDROID)
            fx.service.registerInstallation(userId = 1, installationId = "bad", platform = DevicePlatform.ANDROID)
            fx.service.registerInstallation(userId = 1, installationId = "good-b", platform = DevicePlatform.ANDROID)
            fx.pushSender.failNextSendTo("bad", InvalidPushTargetException("token gone"))

            fx.service.sendPush(userId = 1, data = mapOf("k" to "v"))

            assertEquals(
                setOf("good-a", "good-b"),
                fx.pushSender.sent
                    .map { it.installationId }
                    .toSet(),
                "both healthy installations must still receive the push despite the sibling failure",
            )
        }
    }

    @Test
    fun `sendPush reports transient failures after delivering to later installations`() {
        runBlocking {
            val fx = Fixture()
            val installationIds =
                (0..PUSH_MAX_CONCURRENT_CALLS).map { index ->
                    val installationId = if (index == 0) "offline" else "device-$index"
                    fx.repository.seed(
                        userId = 1,
                        installationId = installationId,
                        platform = DevicePlatform.ANDROID,
                    )
                    installationId
                }
            fx.pushSender.failNextSendTo("offline", TransientPushDeliveryException("network unavailable"))

            val failure =
                assertFailsWith<DeviceInstallationDeliveryException> {
                    fx.service.sendPush(userId = 1, data = mapOf("k" to "v"))
                }

            assertEquals(1, failure.failedInstallationCount)
            val sentInstallationIds =
                fx.pushSender.sent
                    .map { it.installationId }
                    .toSet()
            assertEquals(
                installationIds.filterNot { it == "offline" }.toSet(),
                sentInstallationIds,
                "later pages must still be sent after an earlier installation fails",
            )
            val remainingInstallationIds =
                fx.repository
                    .findAllForUser(1)
                    .map { it.installationId }
                    .toSet()
            assertEquals(
                installationIds.toSet(),
                remainingInstallationIds,
                "transient failures must not trigger stale-installation cleanup",
            )
        }
    }

    @Test
    fun `sendPush self-heals an installation FCM reports as invalid, leaving the others untouched`() {
        runBlocking {
            val fx = Fixture()
            fx.service.registerInstallation(userId = 1, installationId = "good", platform = DevicePlatform.ANDROID)
            fx.service.registerInstallation(userId = 1, installationId = "stale", platform = DevicePlatform.ANDROID)
            fx.pushSender.failNextSendTo("stale", InvalidPushTargetException("token gone"))

            fx.service.sendPush(userId = 1, data = mapOf("k" to "v"))

            val remaining = fx.repository.findAllForUser(1).map { it.installationId }
            assertEquals(listOf("good"), remaining, "the stale installation should have deleted itself")
            assertTrue(fx.pushSender.sent.any { it.installationId == "good" })
        }
    }

    @Test
    fun `sendPush reports invalid-target cleanup failures after attempting other installations`() {
        runBlocking {
            val backingRepository = FakeDeviceInstallationRepository()
            val repository =
                object : DeviceInstallationRepository by backingRepository {
                    override suspend fun deleteIfCurrent(installation: DeviceInstallation): Boolean =
                        error("simulated cleanup failure")
                }
            val pushSender = FakePushNotificationSender()
            val service = DeviceInstallationServiceI(repository, NoopTransactionalRunner(), pushSender)
            service.registerInstallation(userId = 1, installationId = "healthy", platform = DevicePlatform.ANDROID)
            service.registerInstallation(userId = 1, installationId = "stale", platform = DevicePlatform.ANDROID)
            pushSender.failNextSendTo("stale", InvalidPushTargetException("token gone"))

            val failure =
                assertFailsWith<DeviceInstallationDeliveryException> {
                    service.sendPush(userId = 1, data = mapOf("k" to "v"))
                }

            assertEquals(1, failure.failedInstallationCount)
            assertEquals(
                setOf("healthy", "stale"),
                backingRepository.findAllForUser(1).map { it.installationId }.toSet(),
            )
            assertTrue(pushSender.sent.any { it.installationId == "healthy" })
        }
    }

    @Test
    fun `sendPush delivers only to the original owner when another user attempts to hijack the installation`() {
        runBlocking {
            val fx = Fixture()
            fx.service.registerInstallation(
                userId = 1,
                installationId = "shared-device",
                platform = DevicePlatform.ANDROID,
            )
            assertEquals(
                AppResult.Error(DeviceInstallationError.INSTALLATION_OWNED_BY_ANOTHER_USER),
                fx.service.registerInstallation(
                    userId = 2,
                    installationId = "shared-device",
                    platform = DevicePlatform.IOS,
                ),
            )

            fx.service.sendPush(userId = 2, data = mapOf("k" to "v"))
            assertTrue(fx.pushSender.sent.isEmpty(), "the hijack attempt must not receive pushes")

            fx.service.sendPush(userId = 1, data = mapOf("k" to "v"))
            assertEquals(listOf("shared-device"), fx.pushSender.sent.map { it.installationId })
        }
    }

    @Test
    fun `an invalid response from a stale send cannot remove an installation re-registered in flight`() {
        runBlocking {
            val repository = FakeDeviceInstallationRepository()
            val registrationService =
                DeviceInstallationServiceI(repository, NoopTransactionalRunner(), FakePushNotificationSender())
            val sender =
                object : PushNotificationSender {
                    override suspend fun send(
                        installationId: String,
                        data: Map<String, String>,
                    ) {
                        registrationService.registerInstallation(
                            userId = 1,
                            installationId = installationId,
                            platform = DevicePlatform.IOS,
                        )
                        throw InvalidPushTargetException("old registration is no longer valid")
                    }
                }
            val pushService = DeviceInstallationServiceI(repository, NoopTransactionalRunner(), sender)
            val original =
                assertIs<AppResult.Success<DeviceInstallation>>(
                    pushService.registerInstallation(
                        userId = 1,
                        installationId = "reregistered-during-send",
                        platform = DevicePlatform.ANDROID,
                    ),
                ).data

            pushService.sendPush(userId = 1, data = mapOf("type" to "test"))

            val current = repository.findAllForUser(1).single()
            assertEquals(DevicePlatform.IOS, current.platform)
            assertEquals(original.registrationVersion + 1, current.registrationVersion)
        }
    }

    @Test
    fun `sendPush with no installations registered is a safe no-op`() {
        runBlocking {
            val fx = Fixture()

            fx.service.sendPush(userId = 1, data = mapOf("k" to "v"))

            assertTrue(fx.pushSender.sent.isEmpty())
        }
    }

    @Test
    fun `sendPush reads the watermark and first page in one transaction`() {
        runBlocking {
            val repository = FakeDeviceInstallationRepository()
            val sender = FakePushNotificationSender()
            val tx = CountingTransactionalRunner()
            val service = DeviceInstallationServiceI(repository, tx, sender)
            service.registerInstallation(userId = 1, installationId = "device", platform = DevicePlatform.ANDROID)
            tx.reset()

            service.sendPush(userId = 1, data = mapOf("k" to "v"))

            assertEquals(1, tx.transactionCount)
            assertEquals(listOf("device"), sender.sent.map { it.installationId })
        }
    }

    @Test
    fun `sendPush does not include installations registered after dispatch starts`() {
        runBlocking {
            val repository = FakeDeviceInstallationRepository()
            val registrationService =
                DeviceInstallationServiceI(repository, NoopTransactionalRunner(), FakePushNotificationSender())
            val sent = mutableListOf<String>()
            val sender =
                object : PushNotificationSender {
                    override suspend fun send(
                        installationId: String,
                        data: Map<String, String>,
                    ) {
                        sent += installationId
                        if (installationId == "original") {
                            registrationService.registerInstallation(
                                userId = 1,
                                installationId = "registered-during-send",
                                platform = DevicePlatform.ANDROID,
                            )
                        }
                    }
                }
            val service = DeviceInstallationServiceI(repository, NoopTransactionalRunner(), sender)
            registrationService.registerInstallation(
                userId = 1,
                installationId = "original",
                platform = DevicePlatform.ANDROID,
            )

            service.sendPush(userId = 1, data = mapOf("k" to "v"))

            assertEquals(listOf("original"), sent)
            assertEquals(
                setOf("original", "registered-during-send"),
                repository.findAllForUser(1).map { it.installationId }.toSet(),
            )
        }
    }

    @Test
    fun `sendPush bounds concurrent delivery work to the configured bulkhead size`() {
        runBlocking {
            val repository = FakeDeviceInstallationRepository()
            val tx = CountingTransactionalRunner()
            val activeSends = AtomicInteger()
            val maximumConcurrentSends = AtomicInteger()
            val completedSends = AtomicInteger()
            val sender =
                object : PushNotificationSender {
                    override suspend fun send(
                        installationId: String,
                        data: Map<String, String>,
                    ) {
                        val active = activeSends.incrementAndGet()
                        maximumConcurrentSends.updateAndGet { current -> maxOf(current, active) }
                        try {
                            delay(10)
                            completedSends.incrementAndGet()
                        } finally {
                            activeSends.decrementAndGet()
                        }
                    }
                }
            val service = DeviceInstallationServiceI(repository, tx, sender)
            val installationCount = PUSH_MAX_CONCURRENT_CALLS * 3

            repeat(installationCount) { index ->
                repository.seed(
                    userId = 1,
                    installationId = "device-$index",
                    platform = DevicePlatform.ANDROID,
                )
            }
            tx.reset()

            service.sendPush(userId = 1, data = mapOf("k" to "v"))

            assertEquals(installationCount, completedSends.get())
            assertTrue(maximumConcurrentSends.get() in 2..PUSH_MAX_CONCURRENT_CALLS)
            assertEquals(3, tx.transactionCount, "the initial page shares the watermark transaction")
        }
    }

    @Test
    fun `sendPushOnce routes every installation through the sender single-attempt method`() =
        runBlocking {
            val repository = FakeDeviceInstallationRepository()
            var singleAttemptCalls = 0
            var retryingCalls = 0
            val sender =
                object : PushNotificationSender {
                    override suspend fun send(
                        installationId: String,
                        data: Map<String, String>,
                    ) {
                        retryingCalls++
                    }

                    override suspend fun sendOnce(
                        installationId: String,
                        data: Map<String, String>,
                    ) {
                        singleAttemptCalls++
                    }
                }
            val service = DeviceInstallationServiceI(repository, NoopTransactionalRunner(), sender)
            service.registerInstallation(
                userId = 1,
                installationId = "device-a",
                platform = DevicePlatform.ANDROID,
            )

            service.sendPushOnce(userId = 1, data = mapOf("k" to "v"))

            assertEquals(1, singleAttemptCalls)
            assertEquals(0, retryingCalls)
        }
}
