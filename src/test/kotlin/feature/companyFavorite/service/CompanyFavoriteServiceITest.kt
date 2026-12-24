/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.companyFavorite.service

import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.pagination.pageResultFromOversized
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.company.domain.model.Company
import com.mozgobolt.feature.companyFavorite.domain.CompanyFavoriteRepository
import com.mozgobolt.feature.companyFavorite.domain.model.CompanyFavorite
import com.mozgobolt.feature.companyFavorite.domain.model.CompanyFavoriteError
import com.mozgobolt.feature.proximityNotification.domain.ProximityChunkSequenceFence
import com.mozgobolt.feature.proximityNotification.domain.ProximityNotificationClaimResult
import com.mozgobolt.feature.proximityNotification.domain.ProximityNotificationRepository
import com.mozgobolt.feature.proximityNotification.domain.ProximitySequenceFence
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertBatch
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityAlertPoint
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityNotificationCandidate
import com.mozgobolt.feature.proximityNotification.domain.model.ProximityNotificationRecord
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.user.service.NoopTransactionalRunner
import kotlinx.coroutines.runBlocking
import org.postgresql.util.PSQLException
import org.postgresql.util.ServerErrorMessage
import java.sql.SQLException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

class CompanyFavoriteServiceITest {
    private class FakeCompanyFavoriteRepository : CompanyFavoriteRepository {
        private val favorites = mutableListOf<CompanyFavorite>()
        var throwSqlExceptionOnNextAdd: SQLException? = null

        override suspend fun addIfAbsent(
            userId: Long,
            companyId: Long,
        ): CompanyFavorite? {
            throwSqlExceptionOnNextAdd?.let { failure ->
                throwSqlExceptionOnNextAdd = null
                throw failure
            }
            if (favorites.any { it.userId == userId && it.companyId == companyId }) return null
            val favorite =
                CompanyFavorite(userId = userId, companyId = companyId, createdAt = Instant.now())
            favorites += favorite
            return favorite
        }

        override suspend fun remove(
            userId: Long,
            companyId: Long,
        ): Boolean = favorites.removeAll { it.userId == userId && it.companyId == companyId }

        override suspend fun findAllForUser(userId: Long): List<CompanyFavorite> =
            favorites.filter { it.userId == userId }

        override suspend fun findPageForUser(
            userId: Long,
            limit: Int,
            cursor: IdKeysetCursor?,
        ): PageResult<CompanyFavorite> {
            val matching =
                favorites
                    .filter { it.userId == userId && (cursor == null || it.companyId > cursor.id) }
                    .sortedBy(CompanyFavorite::companyId)
                    .take(limit + 1)
            return pageResultFromOversized(matching, limit)
        }

        override suspend fun findUserIdsFavoritingCompany(companyId: Long): List<Long> =
            favorites.filter { it.companyId == companyId }.map { it.userId }

        override suspend fun exists(
            userId: Long,
            companyId: Long,
        ): Boolean = favorites.any { it.userId == userId && it.companyId == companyId }

        override suspend fun countForUserForUpdate(userId: Long): Long =
            favorites.count { it.userId == userId }.toLong()
    }

    private class FakeProximityNotificationRepository : ProximityNotificationRepository {
        val deletedFor = mutableListOf<Pair<Long, Long>>()

        override suspend fun currentDatabaseTime(): Instant = Instant.now()

        override suspend fun find(
            buyerUserId: Long,
            savedLocationId: Long,
            vehicleId: Long,
        ): ProximityNotificationRecord? = error("not exercised by this test")

        override suspend fun recordEntryAttempted(
            buyerUserId: Long,
            savedLocationId: Long,
            vehicleId: Long,
            attemptedAt: Instant,
        ): ProximityNotificationRecord = error("not exercised by this test")

        override suspend fun claimEntryNotifications(
            batch: ProximityAlertBatch,
            point: ProximityAlertPoint,
            candidates: List<ProximityNotificationCandidate>,
            attemptedAt: Instant,
            cooldownCutoff: Instant,
            sequenceFence: ProximitySequenceFence?,
        ): ProximityNotificationClaimResult = error("not exercised by this test")

        override suspend fun createChunkSequenceFence(
            batch: ProximityAlertBatch,
            points: List<ProximityAlertPoint>,
        ): ProximityChunkSequenceFence = error("not exercised by this test")

        override suspend fun persistChunkSequenceFence(
            batch: ProximityAlertBatch,
            sequenceFence: ProximityChunkSequenceFence,
        ): Boolean = error("not exercised by this test")

        override suspend fun markOutside(
            batch: ProximityAlertBatch,
            point: ProximityAlertPoint,
            savedLocationIds: Collection<Long>,
            sequenceFence: ProximitySequenceFence?,
        ): ProximitySequenceFence? = error("not exercised by this test")

        override suspend fun deleteForUserAndCompany(
            buyerUserId: Long,
            companyId: Long,
        ): Int {
            deletedFor += buyerUserId to companyId
            return 0
        }
    }

    private class FakeCompanyRepository : CompanyRepository {
        private val companiesById = mutableMapOf<Long, Company>()
        val findByIdCalls = mutableListOf<Long>()
        val findByIdForUpdateCalls = mutableListOf<Long>()

        fun seed(id: Long): Company {
            val company = Company(id = id, name = "Company $id", inviteCode = "code-$id", createdAt = Instant.now())
            companiesById[id] = company
            return company
        }

        override suspend fun create(
            name: String,
            inviteCode: String,
        ) = error("not exercised by this test")

        override suspend fun findByInviteCode(inviteCode: String) = error("not exercised by this test")

        override suspend fun findById(companyId: Long): Company? {
            findByIdCalls += companyId
            return companiesById[companyId]
        }

        override suspend fun findByIdForUpdate(companyId: Long): Company? {
            findByIdForUpdateCalls += companyId
            return companiesById[companyId]
        }

        override suspend fun rename(
            companyId: Long,
            newName: String,
            expectedVersion: Long,
        ) = error("not exercised by this test")

        override suspend fun updateInviteCode(
            companyId: Long,
            newInviteCode: String,
        ) = error("not exercised by this test")

        override suspend fun incrementVersion(companyId: Long) = error("not exercised by this test")

        override suspend fun delete(companyId: Long) = error("not exercised by this test")
    }

    private class Fixture {
        val companyRepository = FakeCompanyRepository()
        val syncService = FakeSyncService()
        val favoriteRepository = FakeCompanyFavoriteRepository()
        val proximityNotificationRepository = FakeProximityNotificationRepository()
        val service =
            CompanyFavoriteServiceI(
                favoriteRepository = favoriteRepository,
                proximityNotificationRepository = proximityNotificationRepository,
                companyRepository = companyRepository,
                syncService = syncService,
                tx = NoopTransactionalRunner(),
            )
    }

    @Test
    fun `favoriting an existing company succeeds and records a sync event`() {
        runBlocking {
            val fx = Fixture()
            fx.companyRepository.seed(42)

            val result = fx.service.favoriteCompany(userId = 10, companyId = 42)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(
                listOf(42L),
                fx.service
                    .listFavorites(10)
                    .items
                    .map { it.companyId },
            )
            val favoriteEvent = fx.syncService.recorded.single()
            assertEquals(
                Triple(10L, SyncEntityType.COMPANY_FAVORITE, 42L),
                Triple(favoriteEvent.userId, favoriteEvent.entityType, favoriteEvent.entityId),
            )
            assertEquals(SyncOperation.UPSERT, favoriteEvent.operation)
        }
    }

    @Test
    fun `favoriting a company that doesn't exist is rejected`() {
        runBlocking {
            val fx = Fixture()

            val result = fx.service.favoriteCompany(userId = 10, companyId = 999)

            result.fold(onSuccess = { fail("expected COMPANY_NOT_FOUND but got success") }, onError = {
                assertEquals(CompanyFavoriteError.COMPANY_NOT_FOUND, it)
            })
        }
    }

    @Test
    fun `favoriting beyond the per-user cap returns LIMIT_REACHED while re-favoriting existing stays idempotent`() {
        runBlocking {
            val fx = Fixture()
            (1L..MAX_FAVORITES_PER_USER + 1L).forEach(fx.companyRepository::seed)
            (1L..MAX_FAVORITES_PER_USER).forEach { companyId ->
                fx.service.favoriteCompany(userId = 10, companyId = companyId).fold(
                    onSuccess = {},
                    onError = { fail("expected success for favorite #$companyId but got $it") },
                )
            }

            // Re-favoriting an already-favorited company remains idempotent at cap.
            fx.service.favoriteCompany(userId = 10, companyId = 1L).fold(
                onSuccess = {},
                onError = { fail("expected idempotent success at cap but got $it") },
            )

            // Adding a new favorite beyond cap is rejected.
            fx.service.favoriteCompany(userId = 10, companyId = MAX_FAVORITES_PER_USER + 1L).fold(
                onSuccess = { fail("expected LIMIT_REACHED") },
                onError = { assertEquals(CompanyFavoriteError.LIMIT_REACHED, it) },
            )
        }
    }

    @Test
    fun `favoriting the same company twice is idempotent, not an error, and records only one sync event`() {
        runBlocking {
            val fx = Fixture()
            fx.companyRepository.seed(42)
            fx.service.favoriteCompany(10, 42).fold(onSuccess = {}, onError = { fail("$it") })

            val result = fx.service.favoriteCompany(10, 42)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(
                1,
                fx.service
                    .listFavorites(10)
                    .items.size,
            )
            assertEquals(1, fx.syncService.recorded.size)
            val favoriteEvent = fx.syncService.recorded.single()
            assertEquals(42L, favoriteEvent.entityId)
        }
    }

    @Test
    fun `unfavoriting a company that was favorited removes it and records a sync event`() {
        runBlocking {
            val fx = Fixture()
            fx.companyRepository.seed(42)
            fx.service.favoriteCompany(10, 42).fold(onSuccess = {}, onError = { fail("$it") })

            val result = fx.service.unfavoriteCompany(10, 42)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertTrue(
                fx.service
                    .listFavorites(10)
                    .items
                    .isEmpty(),
            )
            assertEquals(listOf(10L to 42L), fx.proximityNotificationRepository.deletedFor)
            val favoriteEvent = fx.syncService.recorded.last()
            assertEquals(
                Triple(10L, SyncEntityType.COMPANY_FAVORITE, 42L),
                Triple(favoriteEvent.userId, favoriteEvent.entityType, favoriteEvent.entityId),
            )
            assertEquals(SyncOperation.DELETE, favoriteEvent.operation)
        }
    }

    @Test
    fun `unfavoriting a company that was never favorited is a no-op success, not an error`() {
        runBlocking {
            val fx = Fixture()
            fx.companyRepository.seed(42)

            val result = fx.service.unfavoriteCompany(10, 42)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertTrue(fx.syncService.recorded.isEmpty(), "nothing was actually removed, so nothing to sync")
            assertTrue(fx.proximityNotificationRepository.deletedFor.isEmpty())
        }
    }

    @Test
    fun `unfavoriting a nonexistent company returns company not found`() {
        runBlocking {
            val fx = Fixture()

            val result = fx.service.unfavoriteCompany(10, 999)

            result.fold(
                onSuccess = { fail("expected COMPANY_NOT_FOUND but got success") },
                onError = { assertEquals(CompanyFavoriteError.COMPANY_NOT_FOUND, it) },
            )
            assertTrue(fx.syncService.recorded.isEmpty())
        }
    }

    @Test
    fun `favorites never leak across users`() {
        runBlocking {
            val fx = Fixture()
            fx.companyRepository.seed(1)
            fx.companyRepository.seed(2)
            fx.service.favoriteCompany(10, 1).fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.favoriteCompany(20, 2).fold(onSuccess = {}, onError = { fail("$it") })

            assertEquals(
                listOf(1L),
                fx.service
                    .listFavorites(10)
                    .items
                    .map { it.companyId },
            )
            assertEquals(
                listOf(2L),
                fx.service
                    .listFavorites(20)
                    .items
                    .map { it.companyId },
            )
        }
    }

    @Test
    fun `a user with no favorites gets an empty list, not an error`() {
        runBlocking {
            val fx = Fixture()

            assertTrue(
                fx.service
                    .listFavorites(10)
                    .items
                    .isEmpty(),
            )
        }
    }

    @Test
    fun `favoriteCompany and unfavoriteCompany use read-only findById without findByIdForUpdate`() {
        runBlocking {
            val fx = Fixture()
            fx.companyRepository.seed(42)

            fx.service.favoriteCompany(userId = 10, companyId = 42).fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.unfavoriteCompany(userId = 10, companyId = 42).fold(onSuccess = {}, onError = { fail("$it") })

            assertEquals(listOf(42L, 42L), fx.companyRepository.findByIdCalls)
            assertTrue(
                fx.companyRepository.findByIdForUpdateCalls.isEmpty(),
                "favorites must not acquire exclusive FOR UPDATE locks on companies",
            )
        }
    }

    @Test
    fun `favoriteCompany maps deleted-company FK violation to COMPANY_NOT_FOUND`() {
        runBlocking {
            val fx = Fixture()
            fx.companyRepository.seed(42)
            fx.favoriteRepository.throwSqlExceptionOnNextAdd =
                PSQLException(
                    ServerErrorMessage(
                        "Mfk violation\u0000C23503\u0000nfk_company_favorites_company_id__id\u0000",
                    ),
                )

            val result = fx.service.favoriteCompany(userId = 10, companyId = 42)

            result.fold(
                onSuccess = { fail("expected COMPANY_NOT_FOUND on FK violation") },
                onError = { assertEquals(CompanyFavoriteError.COMPANY_NOT_FOUND, it) },
            )
            assertTrue(fx.syncService.recorded.isEmpty())
        }
    }

    @Test
    fun `favoriteCompany propagates unrelated user FK violation instead of mapping COMPANY_NOT_FOUND`() {
        runBlocking {
            val fx = Fixture()
            fx.companyRepository.seed(42)
            fx.favoriteRepository.throwSqlExceptionOnNextAdd =
                PSQLException(
                    ServerErrorMessage(
                        "Muser fk violation\u0000C23503\u0000nfk_company_favorites_user_id__id\u0000",
                    ),
                )

            assertFailsWith<PSQLException> {
                fx.service.favoriteCompany(userId = 10, companyId = 42)
            }
            assertTrue(fx.syncService.recorded.isEmpty())
        }
    }
}
