/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.di

import com.mozgobolt.core.data.audit.ExposedSecurityAuditLog
import com.mozgobolt.core.data.idempotency.deleteIdempotencyKeysForPrincipalInCurrentTransaction
import com.mozgobolt.core.data.idempotency.userPrincipalScope
import com.mozgobolt.core.data.security.TotpGeneratorVerifier
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.audit.SecurityAuditLog
import com.mozgobolt.core.domain.security.TotpSecretCipher
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.compliance.domain.ErasureTombstoneRecorder
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationRepository
import com.mozgobolt.feature.moderation.domain.ModerationRepository
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.user.data.repository.UserMfaRepositoryI
import com.mozgobolt.feature.user.domain.PreparedAccountOperations
import com.mozgobolt.feature.user.domain.TotpMfaService
import com.mozgobolt.feature.user.domain.UserMfaRepository
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.UserService
import com.mozgobolt.feature.user.domain.UserSessionService
import com.mozgobolt.feature.user.service.AccountDeletionSyncChangePlannerI
import com.mozgobolt.feature.user.service.PreparedAccountOperationsI
import com.mozgobolt.feature.user.service.SessionRevocationBus
import com.mozgobolt.feature.user.service.TotpMfaServiceI
import com.mozgobolt.feature.user.service.UserServiceI
import com.mozgobolt.feature.user.service.UserSessionServiceI
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentSessionTerminator
import io.ktor.server.plugins.di.DependencyRegistry

internal fun DependencyRegistry.registerAccountServices() {
    provide<SecurityAuditLog> { ExposedSecurityAuditLog() }
    provide<UserMfaRepository> { UserMfaRepositoryI() }
    provide<TotpMfaService> {
        TotpMfaServiceI(
            userRepository = resolve<UserRepository>(),
            userMfaRepository = resolve<UserMfaRepository>(),
            passwordService = resolve(),
            tokenManager = resolve(),
            totpSecretCipher = resolve<TotpSecretCipher>(),
            totpGeneratorVerifier = TotpGeneratorVerifier(),
            tx = resolve<TransactionalRunner>(),
            auditLog = resolve<SecurityAuditLog>(),
        )
    }
    registerPreparedAccountOperations()
    registerUserSessionService()
    registerUserService()
}

private fun DependencyRegistry.registerPreparedAccountOperations() {
    provide<PreparedAccountOperations> {
        PreparedAccountOperationsI(
            userRepository = resolve<UserRepository>(),
            passwordService = resolve(),
            tokenManager = resolve(),
            passwordValidator = resolve(),
            emailValidator = resolve(),
            emailOutboxRepository = resolve(),
            appConfig = resolve<AppConfig>(),
            tx = resolve<TransactionalRunner>(),
            revocationBus = resolve<SessionRevocationBus>(),
            deviceInstallationRepository = resolve<DeviceInstallationRepository>(),
            syncService = resolve<SyncService>(),
            auditLog = resolve<SecurityAuditLog>(),
            vehicleAssignmentSessionTerminator = resolve<VehicleAssignmentSessionTerminator>(),
        )
    }
}

private fun DependencyRegistry.registerUserSessionService() {
    provide<UserSessionService> {
        val vehicleRepository = resolve<VehicleRepository>()
        val moderationRepository = resolve<ModerationRepository>()
        val accountDeletionSyncChangePlanner =
            AccountDeletionSyncChangePlannerI(
                membershipRepository = resolve<CompanyMembershipRepository>(),
                vehicleAssignmentRepository = resolve<VehicleAssignmentRepository>(),
                vehicleRepository = vehicleRepository,
            )
        UserSessionServiceI(
            userRepository = resolve<UserRepository>(),
            passwordService = resolve(),
            vehicleAssignmentSessionTerminator = resolve<VehicleAssignmentSessionTerminator>(),
            accountDeletionSyncChangePlanner = accountDeletionSyncChangePlanner::plan,
            syncService = resolve(),
            tx = resolve<TransactionalRunner>(),
            revocationBus = resolve<SessionRevocationBus>(),
            idempotencyEraser = { userId ->
                deleteIdempotencyKeysForPrincipalInCurrentTransaction(userPrincipalScope(userId))
            },
            auditLog = resolve<SecurityAuditLog>(),
            deviceInstallationRepository = resolve<DeviceInstallationRepository>(),
            legalHoldChecker = resolve<LegalHoldChecker>(),
            erasureTombstoneRecorder = resolve<ErasureTombstoneRecorder>(),
            vehiclePhotoConsentEraser = { userId ->
                vehicleRepository.clearPhotoConsentAttestedBy(userId)
            },
            moderationReportEraser = { userId ->
                moderationRepository.anonymizeReportsSubmittedBy(userId)
            },
            tokenManager = resolve(),
        )
    }
}

private fun DependencyRegistry.registerUserService() {
    provide<UserServiceI> {
        UserServiceI(
            userRepository = resolve<UserRepository>(),
            passwordService = resolve(),
            tokenManager = resolve(),
            emailValidator = resolve(),
            emailOutboxRepository = resolve(),
            appConfig = resolve<AppConfig>(),
            syncService = resolve<SyncService>(),
            tx = resolve<TransactionalRunner>(),
            revocationBus = resolve<SessionRevocationBus>(),
            auditLog = resolve<SecurityAuditLog>(),
            vehicleAssignmentSessionTerminator = resolve<VehicleAssignmentSessionTerminator>(),
            totpMfaService = resolve<TotpMfaService>(),
            preparedAccountOperations = resolve(),
        )
    }
    provide<UserService> { resolve<UserServiceI>() }
}
