/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.service

import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.feature.company.domain.model.CompanyError
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.domain.renameCompany
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class CompanyServiceAdminActionsTest {
    // --- renameCompany() / deleteCompany() ---

    @Test
    fun `an admin can rename their company`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.createCompany(3, "Unrelated Company").fold(onSuccess = {}, onError = { fail("$it") })
            fx.syncService.recorded.clear()

            val result =
                fx.service.renameCompany(
                    adminUserId = 1,
                    companyId = created.id,
                    newName = "  New Name  ",
                    expectedVersion = created.version,
                )

            result.fold(
                onSuccess = { updated ->
                    assertEquals("New Name", updated.name)
                    assertEquals(created.version + 1L, updated.version)
                },
                onError = { fail("$it") },
            )
            val renameEvents = fx.syncService.recorded.filter { it.entityType == SyncEntityType.COMPANY }
            assertEquals(setOf(1L, 2L), renameEvents.map { it.userId }.toSet())
            assertTrue(renameEvents.all { it.entityId == created.id && it.operation == SyncOperation.UPSERT })
        }
    }

    @Test
    fun `getCompany returns company and role for members and rejects non-members`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })

            val adminDetail =
                fx.service.getCompany(userId = 1, companyId = created.id).fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )
            assertEquals(CompanyRole.ADMIN, adminDetail.role)
            assertEquals(created, adminDetail.company)

            val memberDetail =
                fx.service.getCompany(userId = 2, companyId = created.id).fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )
            assertEquals(CompanyRole.MEMBER, memberDetail.role)

            fx.service.getCompany(userId = 99, companyId = created.id).fold(
                onSuccess = { fail("expected NOT_A_MEMBER") },
                onError = { assertEquals(CompanyError.NOT_A_MEMBER, it) },
            )
        }
    }

    @Test
    fun `renameCompany rejects stale version and invite code regeneration invalidates stale versions`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            val regenerated =
                fx.service.regenerateInviteCode(adminUserId = 1, companyId = created.id).fold(
                    onSuccess = { it },
                    onError = { fail("$it") },
                )
            assertEquals(created.version + 1L, regenerated.version)
            fx.syncService.recorded.clear()

            fx.service
                .renameCompany(
                    adminUserId = 1,
                    companyId = created.id,
                    newName = "Stale Rename",
                    expectedVersion = created.version,
                ).fold(
                    onSuccess = { fail("expected PRECONDITION_FAILED") },
                    onError = { assertEquals(CompanyError.PRECONDITION_FAILED, it) },
                )
            assertTrue(fx.syncService.recorded.isEmpty(), "stale rename must not record sync changes")
        }
    }

    @Test
    fun `a plain member cannot rename the company`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })

            val result =
                fx.service.renameCompany(
                    adminUserId = 2,
                    companyId = created.id,
                    newName = "Hijacked",
                    expectedVersion = 999L,
                )

            result.fold(onSuccess = { fail("expected NOT_ADMIN but got success") }, onError = {
                assertEquals(CompanyError.NOT_ADMIN, it)
            })
        }
    }

    @Test
    fun `a non-member cannot rename or delete a company`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })

            fx.service
                .renameCompany(
                    adminUserId = 99,
                    companyId = created.id,
                    newName = "Hijacked",
                    expectedVersion = 999L,
                ).fold(onSuccess = { fail("expected NOT_A_MEMBER") }, onError = {
                    assertEquals(CompanyError.NOT_A_MEMBER, it)
                })
            fx.service.deleteCompany(99, created.id).fold(onSuccess = { fail("expected NOT_A_MEMBER") }, onError = {
                assertEquals(CompanyError.NOT_A_MEMBER, it)
            })
        }
    }

    @Test
    fun `demoting an admin or deleting a company erases principal idempotency keys and cleans up vehicle pictures`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val company =
                fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, company.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.promoteMember(1, company.id, 2).fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.demoteMember(1, company.id, 2).fold(onSuccess = {}, onError = { fail("$it") })
            assertEquals(listOf(2L), fx.erasedIdempotencyUserIds)

            fx.erasedIdempotencyUserIds.clear()
            val vehicle = fx.vehicleRepository.seed(company.id)
            fx.vehicleRepository.seedWithKey(vehicle.copy(pictureStorageKey = "vehicles/${vehicle.id}/pic.jpg"))

            fx.service.deleteCompany(1, company.id).fold(onSuccess = {}, onError = { fail("$it") })

            assertEquals(setOf(1L, 2L), fx.erasedIdempotencyUserIds.toSet())
            assertEquals(listOf("vehicles/${vehicle.id}/pic.jpg"), fx.enqueuedPictureDeletionKeys)
        }
    }

    @Test
    fun `an admin can delete their company`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })

            val result = fx.service.deleteCompany(adminUserId = 1, companyId = created.id)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertNull(fx.companyRepository.findById(created.id))
        }
    }

    @Test
    fun `deleteCompany rejects deletion with LEGAL_HOLD_ACTIVE when an active company hold exists`() {
        runBlocking {
            val heldCompanies = mutableSetOf<Long>()
            val fx =
                CompanyServiceFixture(
                    legalHoldChecker =
                        object : LegalHoldChecker {
                            override suspend fun hasActiveHoldForUser(userId: Long): Boolean = false

                            override suspend fun hasActiveHoldForCompany(companyId: Long): Boolean =
                                companyId in heldCompanies

                            override suspend fun findActiveHeldUserIds(): Set<Long> = emptySet()

                            override suspend fun findActiveHeldCompanyIds(): Set<Long> = heldCompanies.toSet()

                            override suspend fun hasAnyActiveHold(): Boolean = heldCompanies.isNotEmpty()
                        },
                )
            val created = fx.service.createCompany(1, "Held Co").fold(onSuccess = { it }, onError = { fail("$it") })
            heldCompanies += created.id

            fx.service.deleteCompany(adminUserId = 1, companyId = created.id).fold(
                onSuccess = { fail("expected LEGAL_HOLD_ACTIVE") },
                onError = { assertEquals(CompanyError.LEGAL_HOLD_ACTIVE, it) },
            )
            assertEquals(created.id, fx.companyRepository.findById(created.id)?.id)
        }
    }

    @Test
    fun `company deletion sync tombstones reach every current member`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })
            val vehicle = fx.vehicleRepository.seed(created.id)
            val archivedVehicle =
                fx.vehicleRepository.seed(
                    created.id,
                    archivedAt = Instant.parse("2030-01-01T00:00:00Z"),
                )
            val assignment = fx.assignmentRepository.seedActive(vehicle.id, vendorUserId = 2)
            fx.syncService.recorded.clear()

            val result = fx.service.deleteCompany(adminUserId = 1, companyId = created.id)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            val deleteEvents = fx.syncService.recorded.filter { it.operation == SyncOperation.DELETE }
            assertEquals(
                setOf(1L, 2L),
                deleteEvents
                    .filter { it.entityType == SyncEntityType.COMPANY }
                    .map { it.userId }
                    .toSet(),
            )
            assertEquals(
                setOf(1L, 2L),
                deleteEvents
                    .filter { it.entityType == SyncEntityType.COMPANY_MEMBERSHIP }
                    .map { it.userId }
                    .toSet(),
            )
            val assignmentDelete = fx.syncService.recorded.single { it.entityType == SyncEntityType.VEHICLE_ASSIGNMENT }
            assertEquals(2L, assignmentDelete.userId)
            assertEquals(assignment.id, assignmentDelete.entityId)
            assertEquals(SyncOperation.DELETE, assignmentDelete.operation)
            assertEquals(
                setOf(
                    1L to vehicle.id,
                    1L to archivedVehicle.id,
                    2L to vehicle.id,
                    2L to archivedVehicle.id,
                ),
                fx.syncService.recorded
                    .filter { it.entityType == SyncEntityType.VEHICLE && it.operation == SyncOperation.DELETE }
                    .map { it.userId to it.entityId }
                    .toSet(),
                "every company member must receive a tombstone for each vehicle removed by the cascade",
            )
            val recordedUserIds = fx.syncService.recorded.map { it.userId }
            assertEquals(
                recordedUserIds.sorted(),
                recordedUserIds,
                "multi-user deletion must acquire sync locks in stable user-id order",
            )
        }
    }

    @Test
    fun `company deletion syncs favorite removal to users outside the company`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.companyFavoriteRepository.seed(userId = 3, companyId = created.id)
            fx.syncService.recorded.clear()

            val result = fx.service.deleteCompany(adminUserId = 1, companyId = created.id)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            val favoriteDelete = fx.syncService.recorded.single { it.entityType == SyncEntityType.COMPANY_FAVORITE }
            assertEquals(3L, favoriteDelete.userId)
            assertEquals(created.id, favoriteDelete.entityId)
            assertEquals(SyncOperation.DELETE, favoriteDelete.operation)
        }
    }

    @Test
    fun `deleting a company clears any of its vehicles' active sessions off the live map`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            val vehicle = fx.vehicleRepository.seed(created.id)
            fx.assignmentRepository.seedActive(vehicle.id, vendorUserId = 1)

            val result = fx.service.deleteCompany(adminUserId = 1, companyId = created.id)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(listOf(vehicle.id), fx.locationHub.markedOffline)
        }
    }

    @Test
    fun `deleting an unknown company id is rejected cleanly, not thrown`() {
        runBlocking {
            val fx = CompanyServiceFixture()

            val result = fx.service.deleteCompany(adminUserId = 1, companyId = 404)

            result.fold(onSuccess = { fail("expected NOT_A_MEMBER but got success") }, onError = {
                assertEquals(CompanyError.NOT_A_MEMBER, it)
            })
        }
    }

    // --- listMembers() ---

    @Test
    fun `any member, admin or not, can list the company's members`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })
            val vehicle = fx.vehicleRepository.seed(created.id)
            fx.assignmentRepository.seedActive(vehicle.id, vendorUserId = 1)

            val members =
                fx.service
                    .listMembers(
                        userId = 2,
                        companyId = created.id,
                    ).fold(onSuccess = { it.items }, onError = { fail("$it") })

            assertEquals(setOf(1L, 2L), members.map { it.userId }.toSet())
            assertEquals(listOf(null, null), members.map { it.hasActiveShiftInCompany })
        }
    }

    @Test
    fun `admin member list reports active assignments only for the requested company`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val company =
                fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, company.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.joinCompany(3, company.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })
            val otherCompany =
                fx.service.createCompany(4, "Other Company").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, otherCompany.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })

            val inCompanyVehicle = fx.vehicleRepository.seed(company.id)
            val elsewhereVehicle = fx.vehicleRepository.seed(otherCompany.id)
            fx.assignmentRepository.seedActive(inCompanyVehicle.id, vendorUserId = 1)
            fx.assignmentRepository.seedActive(elsewhereVehicle.id, vendorUserId = 2)

            val members =
                fx.service
                    .listMembers(userId = 1, companyId = company.id)
                    .fold(onSuccess = { it.items }, onError = { fail("$it") })

            assertEquals(
                mapOf(1L to true, 2L to false, 3L to false),
                members.associate { it.userId to it.hasActiveShiftInCompany },
            )
        }
    }

    @Test
    fun `a non-member cannot list members`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })

            val result = fx.service.listMembers(userId = 99, companyId = created.id)

            result.fold(onSuccess = { fail("expected NOT_A_MEMBER but got success") }, onError = {
                assertEquals(CompanyError.NOT_A_MEMBER, it)
            })
        }
    }

    // --- promoteMember() / demoteMember() ---

    @Test
    fun `an admin can promote a plain member to admin`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.joinCompany(3, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })
            fx.syncService.recorded.clear()

            val result = fx.service.promoteMember(adminUserId = 1, companyId = created.id, targetUserId = 2)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(CompanyRole.ADMIN, fx.membershipRepository.find(created.id, 2)?.role)
            assertEquals(
                setOf(1L, 2L, 3L),
                fx.syncService.recorded
                    .filter { it.entityType == SyncEntityType.COMPANY_MEMBERSHIP }
                    .map { it.userId }
                    .toSet(),
            )
        }
    }

    @Test
    fun `a plain member cannot promote anyone`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.joinCompany(3, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })

            val result = fx.service.promoteMember(adminUserId = 2, companyId = created.id, targetUserId = 3)

            result.fold(onSuccess = { fail("expected NOT_ADMIN but got success") }, onError = {
                assertEquals(CompanyError.NOT_ADMIN, it)
            })
        }
    }

    @Test
    fun `promoting someone who isn't a member of the company is rejected`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })

            val result = fx.service.promoteMember(adminUserId = 1, companyId = created.id, targetUserId = 99)

            result.fold(onSuccess = { fail("expected TARGET_NOT_A_MEMBER but got success") }, onError = {
                assertEquals(CompanyError.TARGET_NOT_A_MEMBER, it)
            })
        }
    }

    @Test
    fun `promoting an already-admin member is a harmless no-op`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })

            val result = fx.service.promoteMember(adminUserId = 1, companyId = created.id, targetUserId = 1)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
        }
    }

    @Test
    fun `an admin can demote another admin down to a plain member`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.promoteMember(1, created.id, 2).fold(onSuccess = {}, onError = { fail("$it") })

            val result = fx.service.demoteMember(adminUserId = 1, companyId = created.id, targetUserId = 2)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(CompanyRole.MEMBER, fx.membershipRepository.find(created.id, 2)?.role)
        }
    }

    @Test
    fun `demoting the only admin is rejected — a company must always have at least one`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })

            val result = fx.service.demoteMember(adminUserId = 1, companyId = created.id, targetUserId = 1)

            result.fold(onSuccess = { fail("expected LAST_ADMIN but got success") }, onError = {
                assertEquals(CompanyError.LAST_ADMIN, it)
            })
            assertEquals(CompanyRole.ADMIN, fx.membershipRepository.find(created.id, 1)?.role)
        }
    }

    // --- regenerateInviteCode() ---

    @Test
    fun `an admin can regenerate the company's invite code`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.promoteMember(1, created.id, 2).fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.joinCompany(3, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })
            fx.syncService.recorded.clear()

            val result = fx.service.regenerateInviteCode(adminUserId = 1, companyId = created.id)

            val updated = result.fold(onSuccess = { it }, onError = { fail("expected success but got $it") })
            assertEquals(created.id, updated.id)
            assertNotEquals(created.inviteCode, updated.inviteCode)
            assertEquals(
                setOf(1L, 2L),
                fx.syncService.recorded
                    .filter { it.entityType == SyncEntityType.COMPANY }
                    .map { it.userId }
                    .toSet(),
                "invite code changes are limited to company admins",
            )
        }
    }

    @Test
    fun `the old invite code stops working immediately after regeneration`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.regenerateInviteCode(adminUserId = 1, companyId = created.id).fold(
                onSuccess = {},
                onError = { fail("$it") },
            )

            val joinResult = fx.service.joinCompany(userId = 2, inviteCode = created.inviteCode)

            joinResult.fold(onSuccess = { fail("expected INVALID_INVITE_CODE but got success") }, onError = {
                assertEquals(CompanyError.INVALID_INVITE_CODE, it)
            })
        }
    }

    @Test
    fun `the new invite code works for joining`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            val regenerated =
                fx.service
                    .regenerateInviteCode(adminUserId = 1, companyId = created.id)
                    .fold(onSuccess = { it }, onError = { fail("$it") })

            val joinResult = fx.service.joinCompany(userId = 2, inviteCode = regenerated.inviteCode)

            joinResult.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(CompanyRole.MEMBER, fx.membershipRepository.find(created.id, 2)?.role)
        }
    }

    @Test
    fun `regenerating twice invalidates the first regenerated code too, not just the original`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            val firstRegen =
                fx.service
                    .regenerateInviteCode(adminUserId = 1, companyId = created.id)
                    .fold(onSuccess = { it }, onError = { fail("$it") })

            val secondRegen =
                fx.service
                    .regenerateInviteCode(adminUserId = 1, companyId = created.id)
                    .fold(onSuccess = { it }, onError = { fail("$it") })

            assertNotEquals(firstRegen.inviteCode, secondRegen.inviteCode)
            fx.service.joinCompany(userId = 2, inviteCode = firstRegen.inviteCode).fold(
                onSuccess = { fail("expected the first regenerated code to also be dead, but it still worked") },
                onError = { assertEquals(CompanyError.INVALID_INVITE_CODE, it) },
            )
            fx.service.joinCompany(userId = 3, inviteCode = secondRegen.inviteCode).fold(
                onSuccess = {},
                onError = { fail("expected the second (current) code to work, got $it") },
            )
        }
    }

    @Test
    fun `a plain member cannot regenerate the invite code`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })

            val result = fx.service.regenerateInviteCode(adminUserId = 2, companyId = created.id)

            result.fold(onSuccess = { fail("expected NOT_ADMIN but got success") }, onError = {
                assertEquals(CompanyError.NOT_ADMIN, it)
            })
        }
    }

    @Test
    fun `regenerating the invite code for an unknown company is rejected cleanly, not thrown`() {
        runBlocking {
            val fx = CompanyServiceFixture()

            val result = fx.service.regenerateInviteCode(adminUserId = 1, companyId = 404)

            result.fold(onSuccess = { fail("expected NOT_A_MEMBER but got success") }, onError = {
                assertEquals(CompanyError.NOT_A_MEMBER, it)
            })
        }
    }

    @Test
    fun `demoting one of two admins succeeds, since one admin remains`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.promoteMember(1, created.id, 2).fold(onSuccess = {}, onError = { fail("$it") })

            val result = fx.service.demoteMember(adminUserId = 2, companyId = created.id, targetUserId = 1)

            result.fold(onSuccess = {}, onError = { fail("expected success but got $it") })
            assertEquals(CompanyRole.ADMIN, fx.membershipRepository.find(created.id, 2)?.role)
        }
    }

    @Test
    fun `promoting or demoting a member increments the company version`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })
            assertEquals(1L, created.version)

            fx.service.promoteMember(adminUserId = 1, companyId = created.id, targetUserId = 2).fold(
                onSuccess = {},
                onError = { fail("$it") },
            )
            assertEquals(2L, fx.companyRepository.findById(created.id)?.version)

            fx.service.demoteMember(adminUserId = 1, companyId = created.id, targetUserId = 2).fold(
                onSuccess = {},
                onError = { fail("$it") },
            )
            assertEquals(3L, fx.companyRepository.findById(created.id)?.version)
        }
    }

    @Test
    fun `getCurrentInviteCode returns NOT_A_MEMBER for nonexistent company and uses single JOIN query`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.companyRepository.findByIdCalls.clear()
            fx.companyRepository.findByIdForUpdateCalls.clear()
            fx.companyRepository.findInviteCodeWithMemberRoleCalls.clear()

            val nonexistentResult = fx.service.getCurrentInviteCode(adminUserId = 1, companyId = 999_999L)
            val existingResult = fx.service.getCurrentInviteCode(adminUserId = 1, companyId = created.id)

            nonexistentResult.fold(
                onSuccess = { fail("expected NOT_A_MEMBER") },
                onError = { assertEquals(CompanyError.NOT_A_MEMBER, it) },
            )
            existingResult.fold(
                onSuccess = { assertEquals(created.inviteCode, it) },
                onError = { fail("expected invite code for admin, got $it") },
            )
            assertEquals(
                listOf(999_999L to 1L, created.id to 1L),
                fx.companyRepository.findInviteCodeWithMemberRoleCalls,
            )
            assertTrue(fx.companyRepository.findByIdCalls.isEmpty())
            assertTrue(fx.companyRepository.findByIdForUpdateCalls.isEmpty())
        }
    }

    @Test
    fun `unauthorized callers do not acquire findByIdForUpdate lock on admin or membership mutations`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.companyRepository.findByIdForUpdateCalls.clear()

            fx.service.renameCompany(adminUserId = 99, companyId = created.id, newName = "X", expectedVersion = 1L)
            fx.service.regenerateInviteCode(adminUserId = 99, companyId = created.id)
            fx.service.promoteMember(adminUserId = 99, companyId = created.id, targetUserId = 1)
            fx.service.removeMember(adminUserId = 99, companyId = created.id, targetUserId = 1)
            fx.service.leaveCompany(userId = 99, companyId = created.id)

            assertTrue(
                fx.companyRepository.findByIdForUpdateCalls.isEmpty(),
                "authz checks must run before locking the company row",
            )
        }
    }

    @Test
    fun `joinCompany records a security audit entry on INVALID_INVITE_CODE`() {
        runBlocking {
            val fx = CompanyServiceFixture()

            val result = fx.service.joinCompany(userId = 77L, inviteCode = "badcode1")

            result.fold(
                onSuccess = { fail("expected INVALID_INVITE_CODE") },
                onError = { assertEquals(CompanyError.INVALID_INVITE_CODE, it) },
            )
            val entry = fx.auditEntries.single()
            assertEquals(SecurityAuditEventType.PERMISSION_CHANGED, entry.eventType)
            assertEquals(SecurityAuditOutcome.DENIED, entry.outcome)
            assertEquals(77L, entry.actorUserId)
            assertEquals("COMPANY", entry.targetType)
            assertEquals("INVALID_INVITE_CODE", entry.reasonCode)
        }
    }

    @Test
    fun `promote, demote, regenerateInviteCode, and deleteCompany record ROLE_CHANGED and ADMIN_ACTION audits`() {
        runBlocking {
            val fx = CompanyServiceFixture()
            val created = fx.service.createCompany(1, "FamilyFrost").fold(onSuccess = { it }, onError = { fail("$it") })
            fx.service.joinCompany(2, created.inviteCode).fold(onSuccess = {}, onError = { fail("$it") })

            fx.service.promoteMember(adminUserId = 1, companyId = created.id, targetUserId = 2)
                .fold(onSuccess = {}, onError = { fail("$it") })
            // No-op repeat promote must not append a duplicate ROLE_CHANGED event.
            fx.service.promoteMember(adminUserId = 1, companyId = created.id, targetUserId = 2)
                .fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.demoteMember(adminUserId = 1, companyId = created.id, targetUserId = 2)
                .fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.regenerateInviteCode(adminUserId = 1, companyId = created.id)
                .fold(onSuccess = {}, onError = { fail("$it") })
            fx.service.deleteCompany(adminUserId = 1, companyId = created.id)
                .fold(onSuccess = {}, onError = { fail("$it") })

            val roleChanges = fx.auditEntries.filter { it.eventType == SecurityAuditEventType.ROLE_CHANGED }
            assertEquals(listOf("ADMIN", "MEMBER"), roleChanges.map { it.reasonCode })
            assertTrue(roleChanges.all { it.outcome == SecurityAuditOutcome.SUCCEEDED && it.actorUserId == 1L })
            assertTrue(roleChanges.all { it.targetId == "${created.id}:2" })

            val adminActions = fx.auditEntries.filter { it.eventType == SecurityAuditEventType.ADMIN_ACTION }
            assertEquals(listOf("INVITE_CODE_REGENERATED", "COMPANY_DELETED"), adminActions.map { it.reasonCode })
            assertTrue(adminActions.all { it.outcome == SecurityAuditOutcome.SUCCEEDED && it.actorUserId == 1L })
        }
    }
}
