/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.savedLocation.service

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.pageResultFromOversized
import com.mozgobolt.feature.savedLocation.domain.SavedLocationRepository
import com.mozgobolt.feature.savedLocation.domain.model.SavedLocationConstraints
import com.mozgobolt.feature.savedLocation.domain.model.SavedLocationError
import com.mozgobolt.feature.savedLocation.domain.model.UserSavedLocation
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class SavedLocationServiceITest {
    private class FakeSavedLocationRepository : SavedLocationRepository {
        private val locationsById = mutableMapOf<Long, UserSavedLocation>()
        private var nextId = 1L

        override suspend fun create(
            userId: Long,
            label: String,
            latitude: Double,
            longitude: Double,
            radiusKm: Double,
        ): UserSavedLocation {
            val location =
                UserSavedLocation(
                    id = nextId++,
                    userId = userId,
                    label = label,
                    latitude = latitude,
                    longitude = longitude,
                    radiusKm = radiusKm,
                    createdAt = Instant.now(),
                )
            locationsById[location.id] = location
            return location
        }

        override suspend fun findById(id: Long): UserSavedLocation? = locationsById[id]

        override suspend fun findAllForUser(userId: Long): List<UserSavedLocation> =
            locationsById.values.filter { it.userId == userId }

        override suspend fun countForUserForUpdate(userId: Long): Long =
            locationsById.values.count { it.userId == userId }.toLong()

        override suspend fun findPageForUser(
            userId: Long,
            limit: Int,
            cursor: IdKeysetCursor?,
        ): PageResult<UserSavedLocation> {
            val matching =
                locationsById.values
                    .filter { it.userId == userId && (cursor == null || it.id > cursor.id) }
                    .sortedBy(UserSavedLocation::id)
                    .take(limit + 1)
            return pageResultFromOversized(matching, limit)
        }

        override suspend fun delete(id: Long): Boolean = locationsById.remove(id) != null

        override suspend fun findAllForUsers(userIds: Collection<Long>): List<UserSavedLocation> =
            locationsById.values.filter { it.userId in userIds }
    }

    private class Fixture {
        val repository = FakeSavedLocationRepository()
        val syncService = FakeSyncService()
        val service =
            SavedLocationServiceI(
                savedLocationRepository = repository,
                syncService = syncService,
                tx = NoopTransactionalRunner(),
            )
    }

    @Test
    fun `creating a saved location succeeds and records a sync event`() {
        runBlocking {
            val fx = Fixture()

            val created = fx.service.createSavedLocation(10, "Home", 47.4979, 19.0402, 2.5).requireSuccess()

            assertEquals("Home", created.label)
            assertEquals(
                listOf(created.id),
                fx.service
                    .listSavedLocations(10)
                    .items
                    .map { it.id },
            )
            assertTrue(fx.syncService.recorded.any { it.entityType == SyncEntityType.USER_SAVED_LOCATION })
        }
    }

    @Test
    fun `the label is trimmed before being stored`() {
        runBlocking {
            val fx = Fixture()

            val created = fx.service.createSavedLocation(10, "  Home  ", 47.4979, 19.0402, 2.5).requireSuccess()

            assertEquals("Home", created.label)
        }
    }

    @Test
    fun `saved locations never leak across users`() {
        runBlocking {
            val fx = Fixture()
            fx.service.createSavedLocation(10, "Home", 47.4979, 19.0402, 2.5).requireSuccess()
            fx.service.createSavedLocation(20, "Work", 47.5, 19.1, 1.0).requireSuccess()

            assertEquals(
                listOf("Home"),
                fx.service
                    .listSavedLocations(10)
                    .items
                    .map { it.label },
            )
            assertEquals(
                listOf("Work"),
                fx.service
                    .listSavedLocations(20)
                    .items
                    .map { it.label },
            )
        }
    }

    @Test
    fun `deleting your own saved location succeeds and records a sync event`() {
        runBlocking {
            val fx = Fixture()
            val created = fx.service.createSavedLocation(10, "Home", 47.4979, 19.0402, 2.5).requireSuccess()

            val result = fx.service.deleteSavedLocation(userId = 10, savedLocationId = created.id)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertTrue(
                fx.service
                    .listSavedLocations(10)
                    .items
                    .isEmpty(),
            )
            assertTrue(fx.syncService.recorded.any { it.operation == SyncOperation.DELETE })
        }
    }

    @Test
    fun `deleting a saved location that doesn't exist is rejected`() {
        runBlocking {
            val fx = Fixture()

            val result = fx.service.deleteSavedLocation(userId = 10, savedLocationId = 999)

            result.fold(onSuccess = { fail("expected NOT_FOUND but got success") }, onError = {
                assertEquals(SavedLocationError.NOT_FOUND, it)
            })
        }
    }

    @Test
    fun `deleting another user's saved location is rejected as not found, not forbidden`() {
        runBlocking {
            val fx = Fixture()
            val created = fx.service.createSavedLocation(10, "Home", 47.4979, 19.0402, 2.5).requireSuccess()

            val result = fx.service.deleteSavedLocation(userId = 20, savedLocationId = created.id)

            result.fold(onSuccess = { fail("expected NOT_FOUND but got success") }, onError = {
                assertEquals(SavedLocationError.NOT_FOUND, it)
            })
            assertEquals(
                1,
                fx.service
                    .listSavedLocations(10)
                    .items.size,
                "the victim's location must survive untouched",
            )
        }
    }

    @Test
    fun `creating more than the per-user saved-location cap returns LIMIT_REACHED`() {
        runBlocking {
            val fx = Fixture()
            repeat(SavedLocationConstraints.MAX_SAVED_LOCATIONS_PER_USER) { index ->
                fx.service.createSavedLocation(10, "Spot $index", 47.4979, 19.0402, 2.5).requireSuccess()
            }

            val overflow = fx.service.createSavedLocation(10, "Overflow", 47.4979, 19.0402, 2.5)
            overflow.fold(
                onSuccess = { fail("expected LIMIT_REACHED") },
                onError = { assertEquals(SavedLocationError.LIMIT_REACHED, it) },
            )
            // Another user retains their own independent quota.
            fx.service.createSavedLocation(20, "Other user spot", 47.4979, 19.0402, 2.5).requireSuccess()
        }
    }

    private fun AppResult<UserSavedLocation, SavedLocationError>.requireSuccess(): UserSavedLocation =
        fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
}
