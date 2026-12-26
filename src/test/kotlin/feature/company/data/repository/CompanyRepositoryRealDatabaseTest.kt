/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.data.repository

import com.mozgobolt.core.assertInstantMatchesPostgresPrecision
import com.mozgobolt.core.skipIfNoDocker
import com.mozgobolt.core.withRealDatabase
import com.mozgobolt.feature.company.domain.model.CompanyUpdateFields
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CompanyRepositoryRealDatabaseTest {
    @Test
    fun `company lookup updates and delete reflect persisted rows and missing ids`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = CompanyRepositoryI()
            val company =
                tx.transactional {
                    repository.create(name = "First name", inviteCode = "INVITE01")
                }

            assertEquals(company.id, tx.transactional { repository.findById(company.id)?.id })
            assertEquals(company.id, tx.transactional { repository.findByInviteCode("INVITE01")?.id })
            assertNull(tx.transactional { repository.findById(-1) })
            assertNull(tx.transactional { repository.findByInviteCode("MISSING1") })
            assertNull(tx.transactional { repository.rename(-1, "Missing company", expectedVersion = 1L) })
            assertNull(tx.transactional { repository.updateInviteCode(-1, "MISSING2") })

            assertEquals(1L, company.version)
            assertNull(
                tx.transactional {
                    repository.rename(company.id, "Stale rename", expectedVersion = 99L)
                },
            )
            assertEquals("First name", tx.transactional { repository.findById(company.id)?.name })

            val renamed = tx.transactional { repository.rename(company.id, "Renamed company", expectedVersion = 1L) }
            assertEquals("Renamed company", renamed?.name)
            assertEquals(2L, renamed?.version)

            assertNull(
                tx.transactional {
                    repository.rename(company.id, "Stale second rename", expectedVersion = 1L)
                },
            )

            val inviteUpdated = tx.transactional { repository.updateInviteCode(company.id, "INVITE02") }
            assertEquals("INVITE02", inviteUpdated?.inviteCode)
            assertEquals(3L, inviteUpdated?.version)
            assertNull(tx.transactional { repository.findByInviteCode("INVITE01") })

            assertEquals(true, tx.transactional { repository.delete(company.id) })
            assertEquals(false, tx.transactional { repository.delete(company.id) })
            assertNull(tx.transactional { repository.findById(company.id) })
        }
    }

    @Test
    fun `SQL-like invite codes are matched as literal data`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = CompanyRepositoryI()
            val company =
                tx.transactional {
                    repository.create(name = "Safe company", inviteCode = "INVITE01")
                }

            assertNull(tx.transactional { repository.findByInviteCode("' OR 1=1 --") })
            assertEquals(company.id, tx.transactional { repository.findByInviteCode("INVITE01")?.id })
        }
    }

    @Test
    fun `updateCompany persists and clears V7 mozgobolt metadata with optimistic version check`() {
        skipIfNoDocker()

        withRealDatabase { _, tx ->
            val repository = CompanyRepositoryI()
            val company =
                tx.transactional {
                    repository.create(name = "Pék Kft.", inviteCode = "MOZGO1")
                }
            val attestedAt = Instant.parse("2026-06-01T09:00:00Z")

            val updated =
                tx.transactional {
                    repository.updateCompany(
                        companyId = company.id,
                        fields =
                            CompanyUpdateFields(
                                name = "Pék Kft. Updated",
                                legalName = "Pék és Társa Kft.",
                                registeredSeat = "1051 Budapest, Sas u. 10.",
                                taxNumber = "12345678-2-41",
                                registrationNumber = "BP-MB-12",
                                commercialRegisterNumber = "01-09-123456",
                                mozgoboltNoticeAttestedAt = attestedAt,
                            ),
                        expectedVersion = company.version,
                    )
                }
            assertNotNull(updated)
            assertEquals(2L, updated.version)
            assertEquals("Pék és Társa Kft.", updated.legalName)
            assertEquals("1051 Budapest, Sas u. 10.", updated.registeredSeat)
            assertEquals("12345678-2-41", updated.taxNumber)
            assertEquals("BP-MB-12", updated.registrationNumber)
            assertEquals("01-09-123456", updated.commercialRegisterNumber)
            assertInstantMatchesPostgresPrecision(attestedAt, assertNotNull(updated.mozgoboltNoticeAttestedAt))

            val cleared =
                tx.transactional {
                    repository.updateCompany(
                        companyId = company.id,
                        fields = CompanyUpdateFields(name = "Pék Kft. Updated"),
                        expectedVersion = updated.version,
                    )
                }
            assertNotNull(cleared)
            assertEquals(3L, cleared.version)
            assertNull(cleared.legalName)
            assertNull(cleared.registeredSeat)
            assertNull(cleared.taxNumber)
            assertNull(cleared.registrationNumber)
            assertNull(cleared.commercialRegisterNumber)
            assertNull(cleared.mozgoboltNoticeAttestedAt)
        }
    }
}
