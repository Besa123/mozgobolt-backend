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
import com.mozgobolt.core.domain.media.MediaDeletionOutboxRepository
import com.mozgobolt.core.domain.pagination.JoinedAtIdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.core.domain.patch.PatchField
import com.mozgobolt.core.domain.patch.applyNonNullTo
import com.mozgobolt.core.domain.patch.applyTo
import com.mozgobolt.core.domain.patch.map
import com.mozgobolt.core.domain.security.SecureTokenGenerator
import com.mozgobolt.feature.company.domain.CompanyInviteLookup
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.company.domain.CompanyService
import com.mozgobolt.feature.company.domain.model.Company
import com.mozgobolt.feature.company.domain.model.CompanyConstraints
import com.mozgobolt.feature.company.domain.model.CompanyDetail
import com.mozgobolt.feature.company.domain.model.CompanyError
import com.mozgobolt.feature.company.domain.model.CompanyMemberSummary
import com.mozgobolt.feature.company.domain.model.CompanyMembershipSummary
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.company.domain.model.CompanyUpdateFields
import com.mozgobolt.feature.company.domain.model.UpdateCompanyCommand
import com.mozgobolt.feature.companyFavorite.domain.CompanyFavoriteRepository
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.NoOpLegalHoldChecker
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Instant

private val logger = KotlinLogging.logger {}

@Suppress("LongParameterList") // Explicit ports for one transactional company-management boundary.
class CompanyServiceI(
    private val companyRepository: CompanyRepository,
    private val membershipRepository: CompanyMembershipRepository,
    private val companyFavoriteRepository: CompanyFavoriteRepository,
    private val vehicleRepository: VehicleRepository,
    private val vehicleAssignmentService: VehicleAssignmentService,
    private val syncService: SyncService,
    private val tx: TransactionalRunner,
    private val mediaDeletionOutboxRepository: MediaDeletionOutboxRepository,
    private val auditLog: SecurityAuditLog? = null,
    private val idempotencyEraser: (suspend (userId: Long) -> Unit)? = null,
    private val legalHoldChecker: LegalHoldChecker = NoOpLegalHoldChecker,
) : CompanyService {
    private val membershipOperations =
        CompanyMembershipOperations(
            companyRepository = companyRepository,
            membershipRepository = membershipRepository,
            vehicleAssignmentService = vehicleAssignmentService,
            syncService = syncService,
            tx = tx,
            auditLog = auditLog,
            idempotencyEraser = idempotencyEraser,
        )

    override suspend fun createCompany(
        creatorUserId: Long,
        name: String,
    ): AppResult<Company, CompanyError> {
        val trimmedName = name.trim()

        return tx.transactional {
            setSystemRlsScopeInCurrentTransaction()
            if (membershipRepository.countCompaniesForUserForUpdate(creatorUserId) >=
                CompanyConstraints.MAX_COMPANIES_PER_USER
            ) {
                return@transactional AppResult.Error(CompanyError.COMPANY_LIMIT_REACHED)
            }
            val company =
                companyRepository.create(
                    name = trimmedName,
                    inviteCode = SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                )
            setTenantCompanyIdInCurrentTransaction(company.id)
            // No race to guard here (unlike joinCompany): this is a brand-new company id that
            // nothing else could possibly reference yet, so the first membership insert can never
            // collide with a concurrent one.
            membershipRepository.addIfAbsent(company.id, creatorUserId, CompanyRole.ADMIN)

            syncService.recordChanges(
                listOf(
                    SyncChange(
                        userId = creatorUserId,
                        entityType = SyncEntityType.COMPANY,
                        entityId = company.id,
                        operation = SyncOperation.UPSERT,
                    ),
                    SyncChange(
                        userId = creatorUserId,
                        entityType = SyncEntityType.COMPANY_MEMBERSHIP,
                        entityId = company.id,
                        operation = SyncOperation.UPSERT,
                    ),
                ),
            )

            AppResult.Success(company)
        }
    }

    override suspend fun getCompany(
        userId: Long,
        companyId: Long,
    ): AppResult<CompanyDetail, CompanyError> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            val membership = membershipRepository.find(companyId, userId)
            val company = membership?.let { companyRepository.findById(companyId) }
            when {
                membership == null -> AppResult.Error(CompanyError.NOT_A_MEMBER)
                company == null -> AppResult.Error(CompanyError.COMPANY_NOT_FOUND)
                else -> AppResult.Success(CompanyDetail(company = company, role = membership.role))
            }
        }

    override suspend fun joinCompany(
        userId: Long,
        inviteCode: String,
    ): AppResult<Company, CompanyError> =
        tx.transactional {
            setSystemRlsScopeInCurrentTransaction()
            lockCompanyForInviteJoin(userId, inviteCode).flatMapSuspend { company ->
                setTenantCompanyIdInCurrentTransaction(company.id)
                // insertIgnore-backed: the actual guard against a double-submitted join racing itself
                // is the DB's UNIQUE(company_id, user_id) index. The company-row lock serializes this
                // use with invite-code rotation, and the code is rechecked after acquiring that lock.
                if (membershipRepository.addIfAbsent(company.id, userId, CompanyRole.MEMBER) == null) {
                    AppResult.Error(CompanyError.ALREADY_MEMBER)
                } else {
                    syncService.recordChanges(
                        buildList {
                            add(
                                SyncChange(
                                    userId = userId,
                                    entityType = SyncEntityType.COMPANY,
                                    entityId = company.id,
                                    operation = SyncOperation.UPSERT,
                                ),
                            )
                            addAll(
                                SyncChange.forUsers(
                                    userIds = membershipRepository.findUserIdsForCompany(company.id),
                                    entityType = SyncEntityType.COMPANY_MEMBERSHIP,
                                    entityId = company.id,
                                    operation = SyncOperation.UPSERT,
                                ),
                            )
                        },
                    )
                    AppResult.Success(company)
                }
            }
        }

    private suspend fun lockCompanyForInviteJoin(
        userId: Long,
        inviteCode: String,
    ): AppResult<Company, CompanyError> {
        val companyFoundByInviteCode = companyRepository.findByInviteCode(inviteCode)
        if (companyFoundByInviteCode == null) {
            recordInvalidInviteAttempt(userId)
            return AppResult.Error(CompanyError.INVALID_INVITE_CODE)
        }
        // Acquire users FOR NO KEY UPDATE before companies FOR NO KEY UPDATE (users -> companies order).
        if (membershipRepository.countCompaniesForUserForUpdate(userId) >=
            CompanyConstraints.MAX_COMPANIES_PER_USER
        ) {
            return AppResult.Error(CompanyError.COMPANY_LIMIT_REACHED)
        }
        val company =
            companyRepository
                .findByIdForUpdate(companyFoundByInviteCode.id)
                ?.takeIf { it.inviteCode == inviteCode }
        return if (company == null) {
            recordInvalidInviteAttempt(userId)
            AppResult.Error(CompanyError.INVALID_INVITE_CODE)
        } else {
            AppResult.Success(company)
        }
    }

    override suspend fun updateCompany(command: UpdateCompanyCommand): AppResult<Company, CompanyError> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(command.companyId)
            performCompanyUpdate(
                companyRepository = companyRepository,
                membershipRepository = membershipRepository,
                syncService = syncService,
                command = command,
            )
        }

    override suspend fun deleteCompany(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<Unit, CompanyError> {
        val outcome =
            tx.transactional {
                deleteCompanyInTransaction(adminUserId = adminUserId, companyId = companyId)
            }

        if (outcome.result is AppResult.Success) {
            vehicleAssignmentService.notifyEndedAssignments(outcome.endedAssignments)
        }
        return outcome.result
    }

    private suspend fun lockCompanyForDeleteAsAdmin(
        adminUserId: Long,
        companyId: Long,
    ): AppResult.Error<CompanyError>? {
        requireAdmin(adminUserId, companyId)?.let { return it }
        if (companyRepository.findByIdForDelete(companyId) == null) {
            return AppResult.Error(CompanyError.COMPANY_NOT_FOUND)
        }
        return requireAdmin(adminUserId, companyId)
            ?: if (legalHoldChecker.hasActiveHoldForCompany(companyId)) {
                AppResult.Error(CompanyError.LEGAL_HOLD_ACTIVE)
            } else {
                null
            }
    }

    private suspend fun deleteCompanyInTransaction(
        adminUserId: Long,
        companyId: Long,
    ): CompanyDeleteOutcome {
        setTenantCompanyIdInCurrentTransaction(companyId)
        lockCompanyForDeleteAsAdmin(adminUserId, companyId)?.let {
            return CompanyDeleteOutcome(result = it)
        }

        val favoriteUserIds = companyFavoriteRepository.findUserIdsFavoritingCompany(companyId).toSet()
        val memberUserIds = membershipRepository.findUserIdsForCompany(companyId).toSet()
        val vehicleIds = vehicleRepository.findAllIdsByCompany(companyId)
        val pictureStorageKeys = vehicleRepository.findAllPictureStorageKeysByCompany(companyId)
        val companyAssignments = vehicleAssignmentService.findAllForCompany(companyId)

        // End active sessions before the vehicle/assignment cascade removes the rows needed
        // to identify their live-map entries. The actual hub notification waits until commit.
        val endedAssignments = vehicleAssignmentService.endAllActiveAssignmentsForCompany(companyId)

        // Flyway V1 cascades company memberships, vehicles, assignments, locations, favorites,
        // and pings. Every vehicle and assignment row is synced independently, including
        // archived vehicles and ended shifts owned by vendors who have left this company.
        check(companyRepository.delete(companyId)) {
            "Company disappeared after its row was locked"
        }
        memberUserIds.forEach { memberId -> idempotencyEraser?.invoke(memberId) }
        val assignmentsByVendor = companyAssignments.groupBy { it.vendorUserId }
        val affectedUserIds =
            (assignmentsByVendor.keys + favoriteUserIds + memberUserIds).sorted()

        val syncChanges =
            buildCompanyDeletionSyncChanges(
                CompanyDeletionSnapshot(
                    companyId = companyId,
                    affectedUserIds = affectedUserIds,
                    assignmentsByVendor = assignmentsByVendor,
                    favoriteUserIds = favoriteUserIds,
                    memberUserIds = memberUserIds,
                    vehicleIds = vehicleIds,
                ),
            )
        syncService.recordChanges(syncChanges)
        if (pictureStorageKeys.isNotEmpty()) {
            mediaDeletionOutboxRepository.enqueue(pictureStorageKeys)
        }
        appendAdminActionAudit(
            adminUserId = adminUserId,
            companyId = companyId,
            reasonCode = "COMPANY_DELETED",
        )

        return CompanyDeleteOutcome(
            result = AppResult.Success(Unit),
            endedAssignments = endedAssignments,
            pictureStorageKeys = pictureStorageKeys,
        )
    }

    private suspend fun lockCompanyAsAdmin(
        adminUserId: Long,
        companyId: Long,
    ): AppResult.Error<CompanyError>? {
        requireAdmin(adminUserId, companyId)?.let { return it }
        if (companyRepository.findByIdForUpdate(companyId) == null) {
            return AppResult.Error(CompanyError.COMPANY_NOT_FOUND)
        }
        return requireAdmin(adminUserId, companyId)
    }

    override suspend fun regenerateInviteCode(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<Company, CompanyError> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            lockCompanyAsAdmin(adminUserId, companyId)?.let { return@transactional it }
            val updated =
                companyRepository.updateInviteCode(
                    companyId,
                    SecureTokenGenerator.generate(CompanyConstraints.INVITE_CODE_BYTE_LENGTH),
                )
            if (updated == null) {
                AppResult.Error(CompanyError.COMPANY_NOT_FOUND)
            } else {
                val adminUserIds =
                    membershipRepository
                        .findAllForCompany(companyId)
                        .filter { it.role == CompanyRole.ADMIN }
                        .map(CompanyMemberSummary::userId)
                syncService.recordChanges(
                    SyncChange.forUsers(
                        userIds = adminUserIds,
                        entityType = SyncEntityType.COMPANY,
                        entityId = companyId,
                        operation = SyncOperation.UPSERT,
                    ),
                )
                appendAdminActionAudit(
                    adminUserId = adminUserId,
                    companyId = companyId,
                    reasonCode = "INVITE_CODE_REGENERATED",
                    changedFields = listOf("invite_code"),
                )
                AppResult.Success(updated)
            }
        }

    override suspend fun getCurrentInviteCode(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<String, CompanyError> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            when (val lookup = companyRepository.findInviteCodeWithMemberRole(companyId, adminUserId)) {
                CompanyInviteLookup.CompanyNotFound -> {
                    AppResult.Error(CompanyError.NOT_A_MEMBER)
                }

                is CompanyInviteLookup.Found -> {
                    when (lookup.callerRole) {
                        null -> AppResult.Error(CompanyError.NOT_A_MEMBER)
                        CompanyRole.MEMBER -> AppResult.Error(CompanyError.NOT_ADMIN)
                        CompanyRole.ADMIN -> AppResult.Success(lookup.inviteCode)
                    }
                }
            }
        }

    override suspend fun verifyAdminAccess(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<Unit, CompanyError> =
        tx.transactional {
            setTenantCompanyIdInCurrentTransaction(companyId)
            requireAdmin(adminUserId, companyId) ?: AppResult.Success(Unit)
        }

    override suspend fun listMembers(
        userId: Long,
        companyId: Long,
        maxPageSize: Int,
        cursor: JoinedAtIdKeysetCursor?,
    ): AppResult<PageResult<CompanyMemberSummary>, CompanyError> =
        membershipOperations.listMembers(userId, companyId, maxPageSize, cursor)

    override suspend fun listCompaniesForUser(
        userId: Long,
        maxPageSize: Int,
        cursor: JoinedAtIdKeysetCursor?,
    ): AppResult<PageResult<CompanyMembershipSummary>, CompanyError> =
        membershipOperations.listCompaniesForUser(userId, maxPageSize, cursor)

    override suspend fun promoteMember(
        adminUserId: Long,
        companyId: Long,
        targetUserId: Long,
    ): AppResult<Unit, CompanyError> =
        membershipOperations.changeRole(
            adminUserId = adminUserId,
            companyId = companyId,
            targetUserId = targetUserId,
            newRole = CompanyRole.ADMIN,
        )

    override suspend fun demoteMember(
        adminUserId: Long,
        companyId: Long,
        targetUserId: Long,
    ): AppResult<Unit, CompanyError> =
        membershipOperations.changeRole(
            adminUserId = adminUserId,
            companyId = companyId,
            targetUserId = targetUserId,
            newRole = CompanyRole.MEMBER,
        )

    override suspend fun removeMember(
        adminUserId: Long,
        companyId: Long,
        targetUserId: Long,
    ): AppResult<Unit, CompanyError> =
        membershipOperations.removeMembership(companyId, targetUserId, requireAdminUserId = adminUserId)

    override suspend fun leaveCompany(
        userId: Long,
        companyId: Long,
    ): AppResult<Unit, CompanyError> =
        membershipOperations.removeMembership(companyId, userId, requireAdminUserId = null)

    private suspend fun appendAdminActionAudit(
        adminUserId: Long,
        companyId: Long,
        reasonCode: String,
        changedFields: List<String> = emptyList(),
    ) {
        auditLog?.appendInCurrentTransaction(
            SecurityAuditEntry(
                occurredAt = companyRepository.currentDatabaseTime(),
                eventType = SecurityAuditEventType.ADMIN_ACTION,
                outcome = SecurityAuditOutcome.SUCCEEDED,
                actorUserId = adminUserId,
                actorRole = CompanyRole.ADMIN.name,
                targetType = "COMPANY",
                targetId = companyId.toString(),
                changedFields = changedFields,
                reasonCode = reasonCode,
            ),
        )
    }

    private suspend fun recordInvalidInviteAttempt(userId: Long) {
        logger.warn { "Rejected invalid invite-code attempt for userId=$userId" }
        auditLog?.appendInCurrentTransaction(
            SecurityAuditEntry(
                occurredAt = companyRepository.currentDatabaseTime(),
                eventType = SecurityAuditEventType.PERMISSION_CHANGED,
                outcome = SecurityAuditOutcome.DENIED,
                actorUserId = userId,
                targetType = "COMPANY",
                reasonCode = "INVALID_INVITE_CODE",
            ),
        )
    }

    private suspend fun requireAdmin(
        userId: Long,
        companyId: Long,
    ): AppResult.Error<CompanyError>? = membershipRepository.requireAdminError(userId, companyId)
}

private suspend fun performCompanyUpdate(
    companyRepository: CompanyRepository,
    membershipRepository: CompanyMembershipRepository,
    syncService: SyncService,
    command: UpdateCompanyCommand,
): AppResult<Company, CompanyError> {
    val existing =
        when (val locked = lockCompanyForUpdateAsAdmin(companyRepository, membershipRepository, command)) {
            is AppResult.Error -> return locked
            is AppResult.Success -> locked.data
        }

    val fields =
        resolveCompanyUpdateFields(
            existing = existing,
            command = command,
            currentDatabaseTime = { companyRepository.currentDatabaseTime() },
        )
    val updated =
        companyRepository.updateCompany(
            companyId = command.companyId,
            fields = fields,
            expectedVersion = command.expectedVersion,
        ) ?: return AppResult.Error(CompanyError.PRECONDITION_FAILED)
    syncService.recordChanges(
        SyncChange.forUsers(
            userIds = membershipRepository.findUserIdsForCompany(command.companyId),
            entityType = SyncEntityType.COMPANY,
            entityId = command.companyId,
            operation = SyncOperation.UPSERT,
        ),
    )

    return AppResult.Success(updated)
}

private suspend fun lockCompanyForUpdateAsAdmin(
    companyRepository: CompanyRepository,
    membershipRepository: CompanyMembershipRepository,
    command: UpdateCompanyCommand,
): AppResult<Company, CompanyError> {
    membershipRepository.requireAdminError(command.adminUserId, command.companyId)?.let { return it }
    val existing =
        companyRepository.findByIdForUpdate(command.companyId)
            ?: return AppResult.Error(CompanyError.COMPANY_NOT_FOUND)
    val postLockError = membershipRepository.requireAdminError(command.adminUserId, command.companyId)
    return when {
        postLockError != null -> postLockError
        existing.version != command.expectedVersion -> AppResult.Error(CompanyError.PRECONDITION_FAILED)
        else -> AppResult.Success(existing)
    }
}

private suspend fun resolveCompanyUpdateFields(
    existing: Company,
    command: UpdateCompanyCommand,
    currentDatabaseTime: suspend () -> Instant,
): CompanyUpdateFields {
    val attestedAt =
        when (command.mozgoboltNoticeAttested) {
            PatchField.Omitted -> existing.mozgoboltNoticeAttestedAt
            PatchField.Null -> throw IllegalArgumentException("isMozgoboltNoticeAttested cannot be null")
            is PatchField.Value -> if (command.mozgoboltNoticeAttested.value) currentDatabaseTime() else null
        }
    return CompanyUpdateFields(
        name = command.name.map(String::trim).applyNonNullTo(existing.name),
        legalName = command.legalName.map(String::trim).applyTo(existing.legalName),
        registeredSeat = command.registeredSeat.map(String::trim).applyTo(existing.registeredSeat),
        taxNumber = command.taxNumber.map(String::trim).applyTo(existing.taxNumber),
        registrationNumber = command.registrationNumber.map(String::trim).applyTo(existing.registrationNumber),
        commercialRegisterNumber =
            command.commercialRegisterNumber.map(String::trim).applyTo(existing.commercialRegisterNumber),
        mozgoboltNoticeAttestedAt = attestedAt,
    )
}

private data class CompanyDeleteOutcome(
    val result: AppResult<Unit, CompanyError>,
    val endedAssignments: List<VehicleAssignment> = emptyList(),
    val pictureStorageKeys: List<String> = emptyList(),
)

private data class CompanyDeletionSnapshot(
    val companyId: Long,
    val affectedUserIds: List<Long>,
    val assignmentsByVendor: Map<Long, List<VehicleAssignment>>,
    val favoriteUserIds: Set<Long>,
    val memberUserIds: Set<Long>,
    val vehicleIds: List<Long>,
)

private fun buildCompanyDeletionSyncChanges(snapshot: CompanyDeletionSnapshot): List<SyncChange> =
    buildList {
        snapshot.affectedUserIds.forEach { userId ->
            snapshot.assignmentsByVendor[userId]
                .orEmpty()
                .sortedBy(VehicleAssignment::id)
                .forEach { assignment ->
                    add(
                        SyncChange(
                            userId = userId,
                            entityType = SyncEntityType.VEHICLE_ASSIGNMENT,
                            entityId = assignment.id,
                            operation = SyncOperation.DELETE,
                        ),
                    )
                }
            if (userId in snapshot.favoriteUserIds) {
                add(
                    SyncChange(
                        userId = userId,
                        entityType = SyncEntityType.COMPANY_FAVORITE,
                        entityId = snapshot.companyId,
                        operation = SyncOperation.DELETE,
                    ),
                )
            }
            if (userId in snapshot.memberUserIds) {
                snapshot.vehicleIds.forEach { vehicleId ->
                    add(
                        SyncChange(
                            userId = userId,
                            entityType = SyncEntityType.VEHICLE,
                            entityId = vehicleId,
                            operation = SyncOperation.DELETE,
                        ),
                    )
                }
                add(
                    SyncChange(
                        userId = userId,
                        entityType = SyncEntityType.COMPANY,
                        entityId = snapshot.companyId,
                        operation = SyncOperation.DELETE,
                    ),
                )
                add(
                    SyncChange(
                        userId = userId,
                        entityType = SyncEntityType.COMPANY_MEMBERSHIP,
                        entityId = snapshot.companyId,
                        operation = SyncOperation.DELETE,
                    ),
                )
            }
        }
    }
