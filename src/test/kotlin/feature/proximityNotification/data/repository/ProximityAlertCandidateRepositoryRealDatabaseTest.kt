/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.proximityNotification.data.repository

import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.data.repository.CompanyRepositoryI
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.companyFavorite.data.repository.CompanyFavoriteRepositoryI
import com.mozgobolt.feature.companyFavorite.service.CompanyFavoriteServiceI
import com.mozgobolt.feature.savedLocation.data.repository.SavedLocationRepositoryI
import com.mozgobolt.feature.sync.routing.FakeSyncService
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.domain.model.UserRole
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProximityAlertCandidateRepositoryRealDatabaseTest {
    @Test
    fun `candidate query returns buyer locations favoriting the requested company`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val companyRepository = CompanyRepositoryI()
            val favoriteRepository = CompanyFavoriteRepositoryI()
            val savedLocationRepository = SavedLocationRepositoryI()
            val candidateRepository = ProximityAlertCandidateRepositoryI()
            val (companyId, expectedLocationIds) =
                tx.transactional {
                    val company =
                        companyRepository.create(
                            name = "Candidate query company",
                            inviteCode =
                                SecureTokenGenerator.generate(
                                    CompanyConstraints.INVITE_CODE_BYTE_LENGTH,
                                ),
                        )
                    val otherCompany =
                        companyRepository.create(
                            name = "Other candidate company",
                            inviteCode =
                                SecureTokenGenerator.generate(
                                    CompanyConstraints.INVITE_CODE_BYTE_LENGTH,
                                ),
                        )
                    val vendorUserId =
                        UsersTable
                            .insertAndGetId { row ->
                                row[UsersTable.email] = "candidate-vendor@example.com"
                                row[UsersTable.name] = "Vendor"
                                row[UsersTable.passwordHash] = "unused"
                                row[UsersTable.role] = UserRole.VENDOR
                            }.value
                    favoriteRepository.addIfAbsent(userId = 1, companyId = company.id)
                    favoriteRepository.addIfAbsent(userId = 2, companyId = otherCompany.id)
                    favoriteRepository.addIfAbsent(userId = vendorUserId, companyId = company.id)
                    val firstLocation =
                        savedLocationRepository.create(
                            userId = 1,
                            label = "Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    val secondLocation =
                        savedLocationRepository.create(
                            userId = 1,
                            label = "Work",
                            latitude = 47.5,
                            longitude = 19.05,
                            radiusKm = 2.0,
                        )
                    savedLocationRepository.create(
                        userId = vendorUserId,
                        label = "Vendor",
                        latitude = 47.55,
                        longitude = 19.07,
                        radiusKm = 4.0,
                    )
                    savedLocationRepository.create(
                        userId = 2,
                        label = "Other company",
                        latitude = 47.6,
                        longitude = 19.1,
                        radiusKm = 3.0,
                    )
                    company.id to setOf(firstLocation.id, secondLocation.id)
                }

            val candidates =
                tx.transactional {
                    candidateRepository.findSavedLocationsForCompany(companyId)
                }

            assertEquals(expectedLocationIds, candidates.map { it.id }.toSet())
            assertEquals(setOf(1L), candidates.map { it.userId }.toSet())
        }
    }

    @Test
    fun `candidate recheck does not lock companies FOR SHARE and rejects candidates after unfavorite`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val companyRepository = CompanyRepositoryI()
            val favoriteRepository = CompanyFavoriteRepositoryI()
            val savedLocationRepository = SavedLocationRepositoryI()
            val candidateRepository = ProximityAlertCandidateRepositoryI()
            val (companyId, savedLocationId) =
                tx.transactional {
                    val company =
                        companyRepository.create(
                            name = "Favorite lock company",
                            inviteCode =
                                SecureTokenGenerator.generate(
                                    CompanyConstraints.INVITE_CODE_BYTE_LENGTH,
                                ),
                        )
                    favoriteRepository.addIfAbsent(userId = 1, companyId = company.id)
                    val savedLocation =
                        savedLocationRepository.create(
                            userId = 1,
                            label = "Home",
                            latitude = 47.4979,
                            longitude = 19.0402,
                            radiusKm = 1.0,
                        )
                    company.id to savedLocation.id
                }
            val candidates =
                tx.transactional {
                    candidateRepository.findSavedLocationsForCompany(companyId)
                }
            val candidateIds = candidates.mapTo(mutableSetOf()) { it.id }
            val ready = CompletableDeferred<Set<Long>>()
            val release = CompletableDeferred<Unit>()
            val favoriteService =
                CompanyFavoriteServiceI(
                    favoriteRepository = favoriteRepository,
                    proximityNotificationRepository = ProximityNotificationRepositoryI(),
                    companyRepository = companyRepository,
                    syncService = FakeSyncService(),
                    tx = tx,
                )

            coroutineScope {
                val claim =
                    async(Dispatchers.IO) {
                        tx.transactional {
                            val currentIds =
                                candidateRepository.lockCurrentSavedLocationIdsForCompany(
                                    companyId = companyId,
                                    candidateIds = candidateIds,
                                )
                            ready.complete(currentIds)
                            withTimeout(5_000) { release.await() }
                            currentIds
                        }
                    }
                assertEquals(setOf(savedLocationId), withTimeout(5_000) { ready.await() })

                // Without FOR SHARE on companies, concurrent company updates must proceed immediately.
                val renamedCompany =
                    withTimeout(2_000) {
                        tx.transactional {
                            companyRepository.rename(
                                companyId = companyId,
                                newName = "Renamed Without FOR SHARE Block",
                                expectedVersion = 1L,
                            )
                        }
                    }
                assertNotNull(renamedCompany)

                val unfavorite =
                    async(Dispatchers.IO) {
                        favoriteService.unfavoriteCompany(userId = 1, companyId = companyId)
                    }
                // FOR KEY SHARE OF company_favorites must serialize unfavorite until claim commits.
                assertNull(
                    withTimeoutOrNull(250) { unfavorite.await() },
                    "unfavoriteCompany must block while claim holds FOR KEY SHARE OF company_favorites",
                )
                assertFalse(unfavorite.isCompleted)
                release.complete(Unit)

                assertEquals(setOf(savedLocationId), claim.await())
                unfavorite.await().fold(
                    onSuccess = {},
                    onError = { error("expected unfavorite to succeed but got $it") },
                )
            }

            val staleCandidates =
                tx.transactional {
                    candidateRepository.lockCurrentSavedLocationIdsForCompany(
                        companyId = companyId,
                        candidateIds = candidateIds,
                    )
                }
            assertTrue(staleCandidates.isEmpty())
        }
    }
}
