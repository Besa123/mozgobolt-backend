/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.data.repository

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallation
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationConstraints
import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationError
import com.mozgobolt.feature.deviceInstallation.domain.model.DevicePlatform
import com.mozgobolt.feature.deviceInstallation.service.DeviceInstallationServiceI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Exercises global FID uniqueness, ownership transfer, registration revisions, and the real
 * PostgreSQL constraints and delete predicates behind push delivery.
 */
class DeviceInstallationRepositoryRealDatabaseTest {
    private fun newRepository(): DeviceInstallationRepositoryI =
        DeviceInstallationRepositoryI(installationHashKey = UUID.randomUUID().toString())

    @Test
    fun `blank installation hash key fails closed`() {
        assertFailsWith<IllegalArgumentException> { DeviceInstallationRepositoryI("") }
        assertFailsWith<IllegalArgumentException> { DeviceInstallationRepositoryI("   ") }
    }

    @Test
    fun `two concurrent registrations of the same installation id for the same user only ever leave one row`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = newRepository()
            val now = Instant.now()

            coroutineScope {
                val first =
                    async { tx.transactional { repository.register(1, "device-a", DevicePlatform.ANDROID, now) } }
                val second =
                    async { tx.transactional { repository.register(1, "device-a", DevicePlatform.ANDROID, now) } }
                listOf(first.await(), second.await())
            }

            val allInstallations = tx.transactional { repository.findAllForUser(1) }
            assertEquals(1, allInstallations.size, "only one row must actually exist, regardless of which call won")
            assertEquals(2L, allInstallations.single().registrationVersion)
        }
    }

    @Test
    fun `registering an existing installation updates mutable fields and preserves its creation time`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = newRepository()
            val createdAt = Instant.parse("2026-01-01T10:00:00Z")
            val updatedAt = createdAt.plusSeconds(60)

            val created =
                assertIs<AppResult.Success<DeviceInstallation>>(
                    tx.transactional {
                        repository.register(1, "device-a", DevicePlatform.ANDROID, createdAt)
                    },
                ).data
            val refreshed =
                assertIs<AppResult.Success<DeviceInstallation>>(
                    tx.transactional {
                        repository.register(1, "device-a", DevicePlatform.IOS, updatedAt)
                    },
                ).data

            assertEquals(created.id, refreshed.id)
            assertEquals(createdAt, refreshed.createdAt)
            assertEquals(updatedAt, refreshed.updatedAt)
            assertEquals(DevicePlatform.IOS, refreshed.platform)
            assertEquals(2L, refreshed.registrationVersion)
        }
    }

    @Test
    fun `installation pages preserve user scope, order, and the captured upper bound`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = newRepository()
            val now = Instant.parse("2026-01-01T10:00:00Z")
            val expected =
                tx.transactional {
                    val first =
                        assertIs<AppResult.Success<DeviceInstallation>>(
                            repository.register(1, "first", DevicePlatform.ANDROID, now),
                        ).data
                    repository.register(2, "another-user", DevicePlatform.IOS, now)
                    val second =
                        assertIs<AppResult.Success<DeviceInstallation>>(
                            repository.register(1, "second", DevicePlatform.ANDROID, now),
                        ).data
                    val third =
                        assertIs<AppResult.Success<DeviceInstallation>>(
                            repository.register(1, "third", DevicePlatform.IOS, now),
                        ).data
                    listOf(first, second, third)
                }
            val throughId = tx.transactional { repository.findLatestIdForUser(1) }
            val firstPage =
                tx.transactional {
                    repository.findPageForUser(
                        userId = 1,
                        afterId = null,
                        throughId = requireNotNull(throughId),
                        limit = 2,
                    )
                }
            val lateRegistration =
                assertIs<AppResult.Success<DeviceInstallation>>(
                    tx.transactional {
                        repository.register(1, "late", DevicePlatform.ANDROID, now.plusSeconds(1))
                    },
                ).data
            val secondPage =
                tx.transactional {
                    repository.findPageForUser(
                        userId = 1,
                        afterId = firstPage.last().id,
                        throughId = requireNotNull(throughId),
                        limit = 2,
                    )
                }

            assertEquals(expected.map { it.id }, (firstPage + secondPage).map { it.id })
            assertEquals(2, firstPage.size)
            assertEquals(1, secondPage.size)
            assertTrue((firstPage + secondPage).none { it.id == lateRegistration.id })
        }
    }

    @Test
    fun `registering the same installation id for another user is rejected without transferring ownership`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = newRepository()
            val createdAt = Instant.parse("2026-01-01T10:00:00Z")
            val attemptAt = createdAt.plusSeconds(60)

            val original =
                assertIs<AppResult.Success<DeviceInstallation>>(
                    tx.transactional {
                        repository.register(1, "shared-device", DevicePlatform.ANDROID, createdAt)
                    },
                ).data
            val rejected =
                tx.transactional {
                    repository.register(2, "shared-device", DevicePlatform.IOS, attemptAt)
                }

            assertEquals(AppResult.Error(DeviceInstallationError.INSTALLATION_OWNED_BY_ANOTHER_USER), rejected)
            assertEquals(listOf(original), tx.transactional { repository.findAllForUser(1) })
            assertTrue(tx.transactional { repository.findAllForUser(2) }.isEmpty())
        }
    }

    @Test
    fun `concurrent registrations of one installation for different users yield one owner and one conflict`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = newRepository()
            val now = Instant.now()
            val start = CyclicBarrier(2)

            val results =
                coroutineScope {
                    val first =
                        async(Dispatchers.IO) {
                            start.await(10, TimeUnit.SECONDS)
                            tx.transactional { repository.register(1, "racing-fid", DevicePlatform.ANDROID, now) }
                        }
                    val second =
                        async(Dispatchers.IO) {
                            start.await(10, TimeUnit.SECONDS)
                            tx.transactional { repository.register(2, "racing-fid", DevicePlatform.IOS, now) }
                        }
                    listOf(first.await(), second.await())
                }

            assertEquals(1, results.count { it is AppResult.Success })
            assertEquals(
                1,
                results.count { it == AppResult.Error(DeviceInstallationError.INSTALLATION_OWNED_BY_ANOTHER_USER) },
            )
            val persisted =
                tx.transactional {
                    repository.findAllForUser(1) + repository.findAllForUser(2)
                }
            assertEquals(1, persisted.size)
            assertTrue(persisted.single().userId in setOf(1L, 2L))
            assertEquals(1L, persisted.single().registrationVersion)
        }
    }

    @Test
    fun `user-scoped unregister cannot delete another user's installation`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = newRepository()
            val now = Instant.now()
            tx.transactional {
                repository.register(1, "shared-id", DevicePlatform.ANDROID, now)
                repository.register(1, "keep-id", DevicePlatform.IOS, now)
            }

            assertTrue(tx.transactional { repository.findAllForUser(3) }.isEmpty())
            assertFalse(tx.transactional { repository.deleteForUser(2, "shared-id") })
            assertEquals(
                setOf("shared-id", "keep-id"),
                tx.transactional { repository.findAllForUser(1) }.map { it.installationId }.toSet(),
            )
            assertTrue(tx.transactional { repository.deleteForUser(1, "shared-id") })
            assertFalse(tx.transactional { repository.deleteForUser(1, "shared-id") })
        }
    }

    @Test
    fun `id-based unregister only deletes when the installation belongs to the caller`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = newRepository()
            val now = Instant.now()
            val ownedInstallationId = UUID.randomUUID().toString()
            val keptInstallationId = UUID.randomUUID().toString()
            val (owned, kept) =
                tx.transactional {
                    val ownedResult =
                        assertIs<AppResult.Success<DeviceInstallation>>(
                            repository.register(1, ownedInstallationId, DevicePlatform.ANDROID, now),
                        ).data
                    val keptResult =
                        assertIs<AppResult.Success<DeviceInstallation>>(
                            repository.register(1, keptInstallationId, DevicePlatform.IOS, now),
                        ).data
                    ownedResult to keptResult
                }

            assertFalse(tx.transactional { repository.deleteByIdForUser(userId = 1, id = Long.MAX_VALUE) })
            assertFalse(tx.transactional { repository.deleteByIdForUser(userId = 2, id = owned.id) })
            assertEquals(
                setOf(owned.id, kept.id),
                tx.transactional { repository.findAllForUser(1) }.map { it.id }.toSet(),
            )
            assertTrue(tx.transactional { repository.deleteByIdForUser(userId = 1, id = owned.id) })
            assertFalse(tx.transactional { repository.deleteByIdForUser(userId = 1, id = owned.id) })
            assertEquals(listOf(kept), tx.transactional { repository.findAllForUser(1) })
        }
    }

    @Test
    fun `stale cleanup cannot delete a re-registered installation and current cleanup is conditional`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = newRepository()
            val now = Instant.parse("2026-01-01T10:00:00Z")
            val original =
                assertIs<AppResult.Success<DeviceInstallation>>(
                    tx.transactional {
                        repository.register(1, "shared-id", DevicePlatform.ANDROID, now)
                    },
                ).data
            val updated =
                assertIs<AppResult.Success<DeviceInstallation>>(
                    tx.transactional {
                        repository.register(1, "shared-id", DevicePlatform.IOS, now.plusSeconds(1))
                    },
                ).data

            assertFalse(tx.transactional { repository.deleteIfCurrent(original) })
            assertEquals(listOf(updated), tx.transactional { repository.findAllForUser(1) })
            assertTrue(tx.transactional { repository.deleteIfCurrent(updated) })
            assertFalse(tx.transactional { repository.deleteIfCurrent(updated) })
            assertTrue(tx.transactional { repository.findAllForUser(1) }.isEmpty())
        }
    }

    @Test
    fun `the declared maximum installation id length can be registered with a bounded unique index`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = newRepository()
            val installationId = "a".repeat(DeviceInstallationConstraints.INSTALLATION_ID_MAX_LENGTH)

            val registered =
                assertIs<AppResult.Success<DeviceInstallation>>(
                    tx.transactional {
                        repository.register(1, installationId, DevicePlatform.ANDROID, Instant.now())
                    },
                ).data

            assertEquals(installationId, registered.installationId)
            assertEquals(listOf(registered), tx.transactional { repository.findAllForUser(1) })
        }
    }

    @Test
    fun `registration rejects a missing user through its database foreign key`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = newRepository()
            val failure =
                assertFails {
                    tx.transactional {
                        repository.register(
                            userId = Long.MAX_VALUE,
                            installationId = "orphan-installation",
                            platform = DevicePlatform.ANDROID,
                            now = Instant.now(),
                        )
                    }
                }

            assertTrue(
                generateSequence<Throwable>(failure) { it.cause }
                    .filterIsInstance<SQLException>()
                    .any { it.sqlState == "23503" },
                "expected PostgreSQL foreign-key violation for a missing user",
            )
            assertTrue(tx.transactional { repository.findAllForUser(1) }.isEmpty())
        }
    }

    @Test
    fun `concurrent registrations serialize per user and never exceed MAX_INSTALLATIONS_PER_USER`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = newRepository()
            val service =
                DeviceInstallationServiceI(
                    deviceInstallationRepository = repository,
                    tx = tx,
                    pushNotificationSender =
                        object : com.mozgobolt.core.domain.push.PushNotificationSender {
                            override suspend fun send(
                                installationId: String,
                                data: Map<String, String>,
                            ) = Unit
                        },
                )
            val totalAttempts = DeviceInstallationConstraints.MAX_INSTALLATIONS_PER_USER + 5
            val barrier = CyclicBarrier(totalAttempts)

            val results =
                coroutineScope {
                    (1..totalAttempts)
                        .map { index ->
                            async(Dispatchers.IO) {
                                barrier.await(5, TimeUnit.SECONDS)
                                service.registerInstallation(
                                    userId = 1L,
                                    installationId = "concurrent-device-$index-${UUID.randomUUID()}",
                                    platform = DevicePlatform.ANDROID,
                                )
                            }
                        }.awaitAll()
                }

            assertEquals(totalAttempts, results.count { it is AppResult.Success })
            assertEquals(
                DeviceInstallationConstraints.MAX_INSTALLATIONS_PER_USER,
                tx.transactional { repository.findAllForUser(1L).size },
            )
        }
    }
}
