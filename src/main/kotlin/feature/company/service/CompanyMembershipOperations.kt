/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.company.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.core.database.setTenantCompanyIdInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.audit.SecurityAuditEntry
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditLog
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import com.mozgobolt.core.domain.pagination.JoinedAtIdKeysetCursor
import com.mozgobolt.core.domain.pagination.MAX_ALLOWED_PAGE_SIZE
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.company.domain.MembershipCheck
import com.mozgobolt.feature.company.domain.model.CompanyError
import com.mozgobolt.feature.company.domain.model.CompanyMemberSummary
import com.mozgobolt.feature.company.domain.model.CompanyMembershipSummary
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.domain.requireAdminMembership
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment

private const val MIN_ADMINS_BEFORE_REMOVING_ONE_MORE = 2

internal suspend fun CompanyMembershipRepository.requireAdminError(
    userId: Long,
    companyId: Long,
): AppResult.Error<CompanyError>? =
    when (requireAdminMembership(companyId, userId)) {
        MembershipCheck.NotAMember -> AppResult.Error(CompanyError.NOT_A_MEMBER)
        MembershipCheck.NotAdmin -> AppResult.Error(CompanyError.NOT_ADMIN)
        is MembershipCheck.Admin -> null
    }

internal class CompanyMembershipOperations(
    private val companyRepository: CompanyRepository,
    private val membershipRepository: CompanyMembershipRepository,
    private val vehicleAssignmentService: VehicleAssignmentService,
    private val syncService: SyncService,
    private val tx: TransactionalRunner,
    private val auditLog: SecurityAuditLog? = null,
    private val idempotencyEraser: (suspend (userId: Long) -> Unit)? = null,
) {
    suspend fun listMembers(
        userId: Long,
        companyId: Long,
        maxPageSize: Int,
        cursor: JoinedAtIdKeysetCursor?,
    ): AppResult<PageResult<CompanyMemberSummary>, CompanyError> {
        val boundedLimit = maxPageSize.coerceIn(1, MAX_ALLOWED_PAGE_SIZE)
        return tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            val callerMembership =
                membershipRepository.find(companyId, userId)
                    ?: return@transactional AppResult.Error(CompanyError.NOT_A_MEMBER)

            val page = membershipRepository.findPageForCompany(companyId, boundedLimit, cursor)
            if (callerMembership.role != CompanyRole.ADMIN) {
                AppResult.Success(page)
            } else {
                val activeVendorUserIds =
                    vehicleAssignmentService
                        .findActiveForCompany(companyId)
                        .map { it.vendorUserId }
                        .toSet()
                AppResult.Success(
                    PageResult(
                        items =
                            page.items.map { member ->
                                member.copy(hasActiveShiftInCompany = member.userId in activeVendorUserIds)
                            },
                        hasMore = page.hasMore,
                    ),
                )
            }
        }
    }

    suspend fun listCompaniesForUser(
        userId: Long,
        maxPageSize: Int,
        cursor: JoinedAtIdKeysetCursor?,
    ): AppResult<PageResult<CompanyMembershipSummary>, CompanyError> {
        val boundedLimit = maxPageSize.coerceIn(1, MAX_ALLOWED_PAGE_SIZE)
        return tx.transactional {
            setSystemRlsScopeInCurrentTransaction()
            AppResult.Success(
                membershipRepository.findCompanySummariesPageForUser(
                    userId = userId,
                    limit = boundedLimit,
                    cursor = cursor,
                ),
            )
        }
    }

    suspend fun changeRole(
        adminUserId: Long,
        companyId: Long,
        targetUserId: Long,
        newRole: CompanyRole,
    ): AppResult<Unit, CompanyError> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            lockCompanyAsAdmin(adminUserId, companyId)?.let { return@transactional it }

            val target = membershipRepository.find(companyId, targetUserId)
            when {
                target == null -> {
                    AppResult.Error(CompanyError.TARGET_NOT_A_MEMBER)
                }

                target.role == newRole -> {
                    AppResult.Success(Unit)
                }

                else -> {
                    applyRoleChange(
                        adminUserId = adminUserId,
                        companyId = companyId,
                        targetUserId = targetUserId,
                        previousRole = target.role,
                        newRole = newRole,
                    )
                }
            }
        }

    private suspend fun lockCompanyAsAdmin(
        adminUserId: Long,
        companyId: Long,
    ): AppResult.Error<CompanyError>? {
        membershipRepository.requireAdminError(adminUserId, companyId)?.let { return it }
        if (companyRepository.findByIdForUpdate(companyId) == null) {
            return AppResult.Error(CompanyError.COMPANY_NOT_FOUND)
        }
        return membershipRepository.requireAdminError(adminUserId, companyId)
    }

    private suspend fun applyRoleChange(
        adminUserId: Long,
        companyId: Long,
        targetUserId: Long,
        previousRole: CompanyRole,
        newRole: CompanyRole,
    ): AppResult<Unit, CompanyError> {
        val isDemotion = previousRole == CompanyRole.ADMIN && newRole == CompanyRole.MEMBER
        if (isDemotion) {
            requireNotLastAdmin(companyId)?.let { return it }
        }

        membershipRepository.updateRole(companyId, targetUserId, newRole)
        if (isDemotion) {
            idempotencyEraser?.invoke(targetUserId)
        }
        companyRepository.incrementVersion(companyId)
        syncService.recordChanges(
            SyncChange.forUsers(
                userIds = membershipRepository.findUserIdsForCompany(companyId),
                entityType = SyncEntityType.COMPANY_MEMBERSHIP,
                entityId = companyId,
                operation = SyncOperation.UPSERT,
            ),
        )
        appendRoleChangedAudit(adminUserId, companyId, targetUserId, newRole)

        return AppResult.Success(Unit)
    }

    suspend fun removeMembership(
        companyId: Long,
        targetUserId: Long,
        requireAdminUserId: Long?,
    ): AppResult<Unit, CompanyError> {
        val (result, endedAssignment) =
            tx.transactional {
                setTenantCompanyIdInCurrentTransaction(companyId)
                val authError = lockCompanyForMembershipRemoval(companyId, targetUserId, requireAdminUserId)
                if (authError != null) {
                    authError to null
                } else {
                    applyMembershipRemoval(companyId, targetUserId, requireAdminUserId)
                }
            }

        if (result is AppResult.Success) {
            endedAssignment?.let { vehicleAssignmentService.notifyEndedAssignments(listOf(it)) }
        }
        return result
    }

    private suspend fun lockCompanyForMembershipRemoval(
        companyId: Long,
        targetUserId: Long,
        requireAdminUserId: Long?,
    ): AppResult.Error<CompanyError>? {
        authorizeMembershipRemoval(companyId, targetUserId, requireAdminUserId)?.let { return it }
        if (companyRepository.findByIdForUpdate(companyId) == null) {
            return AppResult.Error(CompanyError.COMPANY_NOT_FOUND)
        }
        return requireAdminUserId?.let { membershipRepository.requireAdminError(it, companyId) }
    }

    private suspend fun applyMembershipRemoval(
        companyId: Long,
        targetUserId: Long,
        requireAdminUserId: Long?,
    ): Pair<AppResult<Unit, CompanyError>, VehicleAssignment?> {
        val target =
            membershipRepository.find(companyId, targetUserId)
                ?: return AppResult.Error(CompanyError.TARGET_NOT_A_MEMBER) to null
        val memberUserIds = membershipRepository.findUserIdsForCompany(companyId).toSet()
        val adminUserIds = membershipRepository.findUserIdsForCompany(companyId, CompanyRole.ADMIN).toSet()

        if (target.role == CompanyRole.ADMIN) {
            val lastAdminError = requireNotLastAdmin(companyId)
            if (lastAdminError != null) return lastAdminError to null
        }

        // The assignment service mutates durable state and returns the ended row, but
        // live-map notification is deferred until this owning transaction commits.
        val endedAssignment =
            vehicleAssignmentService.endActiveAssignmentForVendorInCompany(targetUserId, companyId)

        membershipRepository.remove(companyId, targetUserId)
        idempotencyEraser?.invoke(targetUserId)
        syncService.recordChanges(
            buildMembershipRemovalSyncChanges(
                companyId = companyId,
                membershipRecipients = memberUserIds + targetUserId,
                adminRecipients = adminUserIds,
                endedAssignment = endedAssignment,
            ),
        )
        if (requireAdminUserId != null && requireAdminUserId != targetUserId) {
            appendMemberRemovedAudit(requireAdminUserId, companyId, targetUserId)
        }

        return AppResult.Success(Unit) to endedAssignment
    }

    private suspend fun authorizeMembershipRemoval(
        companyId: Long,
        targetUserId: Long,
        requireAdminUserId: Long?,
    ): AppResult.Error<CompanyError>? =
        if (requireAdminUserId != null) {
            membershipRepository.requireAdminError(requireAdminUserId, companyId)
        } else if (membershipRepository.find(companyId, targetUserId) == null) {
            AppResult.Error(CompanyError.TARGET_NOT_A_MEMBER)
        } else {
            null
        }

    private suspend fun requireNotLastAdmin(companyId: Long): AppResult.Error<CompanyError>? =
        AppResult.Error(CompanyError.LAST_ADMIN).takeIf {
            membershipRepository.countAdmins(companyId) < MIN_ADMINS_BEFORE_REMOVING_ONE_MORE
        }

    private suspend fun appendRoleChangedAudit(
        adminUserId: Long,
        companyId: Long,
        targetUserId: Long,
        newRole: CompanyRole,
    ) {
        auditLog?.appendInCurrentTransaction(
            SecurityAuditEntry(
                occurredAt = companyRepository.currentDatabaseTime(),
                eventType = SecurityAuditEventType.ROLE_CHANGED,
                outcome = SecurityAuditOutcome.SUCCEEDED,
                actorUserId = adminUserId,
                actorRole = CompanyRole.ADMIN.name,
                targetType = "COMPANY_MEMBERSHIP",
                targetId = "$companyId:$targetUserId",
                changedFields = listOf("role"),
                reasonCode = newRole.name,
            ),
        )
    }

    private suspend fun appendMemberRemovedAudit(
        adminUserId: Long,
        companyId: Long,
        targetUserId: Long,
    ) {
        auditLog?.appendInCurrentTransaction(
            SecurityAuditEntry(
                occurredAt = companyRepository.currentDatabaseTime(),
                eventType = SecurityAuditEventType.ADMIN_ACTION,
                outcome = SecurityAuditOutcome.SUCCEEDED,
                actorUserId = adminUserId,
                actorRole = CompanyRole.ADMIN.name,
                targetType = "COMPANY_MEMBERSHIP",
                targetId = "$companyId:$targetUserId",
                reasonCode = "MEMBER_REMOVED",
            ),
        )
    }
}

private fun buildMembershipRemovalSyncChanges(
    companyId: Long,
    membershipRecipients: Set<Long>,
    adminRecipients: Set<Long>,
    endedAssignment: VehicleAssignment?,
): List<SyncChange> =
    buildList {
        endedAssignment?.let { assignment ->
            addAll(
                SyncChange.forUsers(
                    userIds = (adminRecipients + assignment.vendorUserId).distinct(),
                    entityType = SyncEntityType.VEHICLE_ASSIGNMENT,
                    entityId = assignment.id,
                    operation = SyncOperation.UPSERT,
                ),
            )
        }
        addAll(
            SyncChange.forUsers(
                userIds = membershipRecipients,
                entityType = SyncEntityType.COMPANY_MEMBERSHIP,
                entityId = companyId,
                operation = SyncOperation.DELETE,
            ),
        )
    }
