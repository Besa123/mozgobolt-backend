/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.data.repository

import com.mozgobolt.core.database.PostgresDatabaseClock
import com.mozgobolt.core.domain.pagination.JoinedAtIdKeysetCursor
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.data.database.CompanyMembershipsTable
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.user.domain.model.UserRole
import org.jetbrains.exposed.v1.jdbc.insert
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CompanyMembershipRepositoryRealDatabaseTest {
    @Test
    fun `joined ordering timestamp comes from the shared PostgreSQL clock`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val membership =
                tx.transactional {
                    val clockBeforeInsert = PostgresDatabaseClock.now()
                    val company =
                        CompanyRepositoryI().create(
                            name = "Clock source",
                            inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                        )
                    val joined =
                        CompanyMembershipRepositoryI().addIfAbsent(
                            companyId = company.id,
                            userId = 1,
                            role = CompanyRole.MEMBER,
                        )
                    val clockAfterInsert = PostgresDatabaseClock.now()
                    Triple(clockBeforeInsert, assertNotNull(joined).joinedAt, clockAfterInsert)
                }

            assertTrue(membership.second in membership.first..membership.third)
        }
    }

    @Test
    fun `keyset pagination orders by joinedAt then id across equal timestamps for members and companies`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val membershipRepo = CompanyMembershipRepositoryI()
            val companyRepo = CompanyRepositoryI()
            val sharedTs = Instant.parse("2026-01-01T10:00:00.123456Z")
            val laterTs = sharedTs.plusSeconds(10)

            val (companyIds, extraUserIds) =
                tx.transactional {
                    val c1 =
                        companyRepo
                            .create(
                                "Co 1",
                                SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                            ).id
                    val c2 =
                        companyRepo
                            .create(
                                "Co 2",
                                SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                            ).id
                    val c3 =
                        companyRepo
                            .create(
                                "Co 3",
                                SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                            ).id
                    val u3 =
                        UsersTable
                            .insert {
                                it[email] = "u3-${UUID.randomUUID()}@example.com"
                                it[name] = "User Three"
                                it[passwordHash] = UUID.randomUUID().toString()
                                it[role] = UserRole.VENDOR
                            }[UsersTable.id]
                            .value
                    val u4 =
                        UsersTable
                            .insert {
                                it[email] = "u4-${UUID.randomUUID()}@example.com"
                                it[name] = "User Four"
                                it[passwordHash] = UUID.randomUUID().toString()
                                it[role] = UserRole.VENDOR
                            }[UsersTable.id]
                            .value

                    listOf(1L, 2L, u3).forEach { uid ->
                        CompanyMembershipsTable.insert {
                            it[companyId] = c1
                            it[userId] = uid
                            it[role] = if (uid == 1L) CompanyRole.ADMIN else CompanyRole.MEMBER
                            it[joinedAt] = sharedTs
                        }
                    }
                    CompanyMembershipsTable.insert {
                        it[companyId] = c1
                        it[userId] = u4
                        it[role] = CompanyRole.MEMBER
                        it[joinedAt] = laterTs
                    }

                    listOf(c2, c3).forEach { cid ->
                        CompanyMembershipsTable.insert {
                            it[companyId] = cid
                            it[userId] = 1L
                            it[role] = CompanyRole.MEMBER
                            it[joinedAt] = sharedTs
                        }
                    }
                    listOf(c1, c2, c3) to listOf(u3, u4)
                }

            val c1 = companyIds[0]
            val c2 = companyIds[1]
            val c3 = companyIds[2]
            val u3 = extraUserIds[0]
            val u4 = extraUserIds[1]

            val memberPage1 = tx.transactional { membershipRepo.findPageForCompany(c1, limit = 2) }
            assertEquals(listOf(1L, 2L), memberPage1.items.map { it.userId })
            assertTrue(memberPage1.hasMore)

            val memberCursor1 =
                JoinedAtIdKeysetCursor(memberPage1.items.last().joinedAt, memberPage1.items.last().membershipId)
            val memberPage2 =
                tx.transactional { membershipRepo.findPageForCompany(c1, limit = 2, cursor = memberCursor1) }
            assertEquals(listOf(u3, u4), memberPage2.items.map { it.userId })
            assertFalse(memberPage2.hasMore)

            val companyPage1 = tx.transactional { membershipRepo.findCompanySummariesPageForUser(1L, limit = 2) }
            assertEquals(listOf(c1, c2), companyPage1.items.map { it.companyId })
            assertTrue(companyPage1.hasMore)

            val companyCursor1 =
                JoinedAtIdKeysetCursor(companyPage1.items.last().joinedAt, companyPage1.items.last().membershipId)
            val companyPage2 =
                tx.transactional {
                    membershipRepo.findCompanySummariesPageForUser(1L, limit = 2, cursor = companyCursor1)
                }
            assertEquals(listOf(c3), companyPage2.items.map { it.companyId })
            assertFalse(companyPage2.hasMore)

            val emptyPage = tx.transactional { membershipRepo.findCompanySummariesPageForUser(999_999L, limit = 10) }
            assertTrue(emptyPage.items.isEmpty())
            assertFalse(emptyPage.hasMore)
        }
    }
}
