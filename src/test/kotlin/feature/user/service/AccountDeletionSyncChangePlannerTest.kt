/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.service.FakeCompanyMembershipRepository
import com.mozgobolt.feature.company.service.FakeCompanyRepository
import com.mozgobolt.feature.company.service.FakeVehicleAssignmentRepository
import com.mozgobolt.feature.company.service.FakeVehicleRepository
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class AccountDeletionSyncChangePlannerTest {
    @Test
    fun `plans membership and full assignment history tombstones only for remaining company members`() {
        runBlocking {
            val deletedUserId = 99L
            val companyRepository = FakeCompanyRepository()
            val membershipRepository = FakeCompanyMembershipRepository(companyRepository)
            val vehicleRepository = FakeVehicleRepository()
            val assignmentRepository = FakeVehicleAssignmentRepository(vehicleRepository)
            val currentCompany = companyRepository.create("Current company", "current-invite")
            val formerCompany = companyRepository.create("Former company", "former-invite")
            membershipRepository.addIfAbsent(currentCompany.id, deletedUserId, CompanyRole.ADMIN)
            membershipRepository.addIfAbsent(currentCompany.id, userId = 2, role = CompanyRole.MEMBER)
            membershipRepository.addIfAbsent(formerCompany.id, userId = 3, role = CompanyRole.ADMIN)
            val currentVehicle = vehicleRepository.seed(currentCompany.id)
            val formerVehicle = vehicleRepository.seed(formerCompany.id)
            val endedAssignment = assignmentRepository.seedActive(currentVehicle.id, deletedUserId)
            assignmentRepository.endAssignment(endedAssignment.id, Instant.now())
            val activeAssignment = assignmentRepository.seedActive(formerVehicle.id, deletedUserId)
            val planner =
                AccountDeletionSyncChangePlannerI(
                    membershipRepository = membershipRepository,
                    vehicleAssignmentRepository = assignmentRepository,
                    vehicleRepository = vehicleRepository,
                )

            val changes = planner.plan(deletedUserId)

            val expectedChanges =
                listOf(
                    SyncChange(
                        userId = 2,
                        entityType = SyncEntityType.VEHICLE_ASSIGNMENT,
                        entityId = endedAssignment.id,
                        operation = SyncOperation.DELETE,
                    ),
                    SyncChange(
                        userId = 3,
                        entityType = SyncEntityType.VEHICLE_ASSIGNMENT,
                        entityId = activeAssignment.id,
                        operation = SyncOperation.DELETE,
                    ),
                    SyncChange(
                        userId = 2,
                        entityType = SyncEntityType.COMPANY_MEMBERSHIP,
                        entityId = currentCompany.id,
                        operation = SyncOperation.DELETE,
                    ),
                )
            assertEquals(expectedChanges, changes)
        }
    }
}
