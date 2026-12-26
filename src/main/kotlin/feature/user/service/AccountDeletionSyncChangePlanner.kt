/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository

/** Plans tombstones for shared entities removed by account deletion, inside its owning transaction. */
typealias AccountDeletionSyncChangePlanner = suspend (userId: Long) -> List<SyncChange>

internal class AccountDeletionSyncChangePlannerI(
    private val membershipRepository: CompanyMembershipRepository,
    private val vehicleAssignmentRepository: VehicleAssignmentRepository,
    private val vehicleRepository: VehicleRepository,
) {
    suspend fun plan(userId: Long): List<SyncChange> {
        setSystemRlsScopeInCurrentTransaction()
        val memberships = membershipRepository.findCompanySummariesForUser(userId)
        val assignments = vehicleAssignmentRepository.findAllForVendor(userId)
        val companyIdsByVehicleId =
            vehicleRepository.findCompanyIdsByVehicleIds(assignments.map { it.vehicleId }.toSet())
        val affectedCompanyIds =
            memberships.map { it.companyId }.toSet() + companyIdsByVehicleId.values
        val memberUserIdsByCompanyId = membershipRepository.findUserIdsForCompanies(affectedCompanyIds)
        val adminUserIdsByCompanyId =
            membershipRepository.findUserIdsForCompanies(
                companyIds = companyIdsByVehicleId.values.toSet(),
                role = CompanyRole.ADMIN,
            )

        return buildList {
            for (assignment in assignments) {
                // A concurrent company cascade records its own assignment tombstones.
                val companyId = companyIdsByVehicleId[assignment.vehicleId] ?: continue
                addAll(
                    changesForOtherMembers(
                        memberUserIds = adminUserIdsByCompanyId[companyId].orEmpty(),
                        deletedUserId = userId,
                        entityType = SyncEntityType.VEHICLE_ASSIGNMENT,
                        entityId = assignment.id,
                    ),
                )
            }

            memberships.forEach { membership ->
                addAll(
                    changesForOtherMembers(
                        memberUserIds = memberUserIdsByCompanyId.getValue(membership.companyId),
                        deletedUserId = userId,
                        entityType = SyncEntityType.COMPANY_MEMBERSHIP,
                        entityId = membership.companyId,
                    ),
                )
            }
        }
    }

    private fun changesForOtherMembers(
        memberUserIds: List<Long>,
        deletedUserId: Long,
        entityType: SyncEntityType,
        entityId: Long,
    ): List<SyncChange> =
        SyncChange.forUsers(
            userIds = memberUserIds.filterNot { it == deletedUserId },
            entityType = entityType,
            entityId = entityId,
            operation = SyncOperation.DELETE,
        )
}
