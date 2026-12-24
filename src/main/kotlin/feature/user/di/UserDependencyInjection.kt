/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.di

import com.mozgobolt.core.data.audit.ExposedSecurityAuditLog
import com.mozgobolt.core.data.idempotency.deleteIdempotencyKeysForPrincipalInCurrentTransaction
import com.mozgobolt.core.data.idempotency.userPrincipalScope
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.audit.SecurityAuditLog
import com.mozgobolt.core.domain.email.EmailService
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.metrics.PrometheusMetrics
import com.mozgobolt.core.modules.parsedEmailOutboxPreviousKeys
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationRepository
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.user.data.repository.UserEmailOutboxRepositoryI
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.data.security.UserEmailTokenCipherI
import com.mozgobolt.feature.user.domain.AuthJourneyMetrics
import com.mozgobolt.feature.user.domain.EmailTokenCipher
import com.mozgobolt.feature.user.domain.NoOpAuthJourneyMetrics
import com.mozgobolt.feature.user.domain.PreparedAccountOperations
import com.mozgobolt.feature.user.domain.UserEmailOutboxRepository
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.UserService
import com.mozgobolt.feature.user.domain.UserSessionService
import com.mozgobolt.feature.user.routing.AuthJourneyMetricsPlugin
import com.mozgobolt.feature.user.service.AccessTokenSessionValidatorI
import com.mozgobolt.feature.user.service.AccountDeletionSyncChangePlannerI
import com.mozgobolt.feature.user.service.MicrometerAuthJourneyMetrics
import com.mozgobolt.feature.user.service.PreparedAccountOperationsI
import com.mozgobolt.feature.user.service.SessionRevocationBus
import com.mozgobolt.feature.user.service.UserEmailOutboxWorker
import com.mozgobolt.feature.user.service.UserSecurityDataRetentionPurger
import com.mozgobolt.feature.user.service.UserServiceI
import com.mozgobolt.feature.user.service.UserSessionServiceI
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentSessionTerminator
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.di.DependencyRegistry
import io.ktor.server.plugins.di.dependencies
import kotlinx.coroutines.launch

private val logger = KotlinLogging.logger {}
private const val PRODUCTION_ENVIRONMENT = "production"

fun Application.configureAuthDependencyInjection() {
    val env = environment.config.propertyOrNull("ktor.environment")?.getString() ?: "local"
    dependencies {
        registerSessionValidatorDependencies()
        registerEmailCipherDependency(env = env)
        registerAccountOutboxDependencies()
        provide<AuthJourneyMetrics> {
            resolve<PrometheusMetrics>().registry?.let(::MicrometerAuthJourneyMetrics) ?: NoOpAuthJourneyMetrics
        }
    }
}

/** Installs the application-level auth-journey SLI recorder. */
fun Application.configureAuthJourneyMetrics() {
    val metrics: AuthJourneyMetrics by dependencies
    install(AuthJourneyMetricsPlugin) {
        this.metrics = metrics
    }
}

private fun DependencyRegistry.registerSessionValidatorDependencies() {
    provide<UserRepository> { UserRepositoryI() }
    provide<SessionRevocationBus> { SessionRevocationBus(resolve()) }
    provide<AccessTokenSessionValidator> {
        AccessTokenSessionValidatorI(
            userRepository = resolve<UserRepository>(),
            tx = resolve<TransactionalRunner>(),
            revocationBus = resolve<SessionRevocationBus>(),
        )
    }
}

private fun DependencyRegistry.registerEmailCipherDependency(env: String) {
    provide<EmailTokenCipher> {
        val security = resolve<AppConfig>().security
        val configured = security.emailOutboxKey.takeIf(String::isNotBlank)
        val keyMaterial =
            when {
                configured != null -> {
                    configured
                }

                env == PRODUCTION_ENVIRONMENT -> {
                    error("EMAIL_OUTBOX_KEY must be configured in production")
                }

                else -> {
                    logger.warn {
                        "EMAIL_OUTBOX_KEY is not set; using a deterministic non-production key"
                    }
                    "non-prod-email-outbox-v1:${security.passwordPepper}"
                }
            }
        val activeKeyId = security.emailOutboxKeyId
        val previousKeys = security.parsedEmailOutboxPreviousKeys()
        val conflicting = previousKeys[activeKeyId]
        require(conflicting == null || conflicting == keyMaterial) {
            "EMAIL_OUTBOX_PREVIOUS_KEYS entry for '$activeKeyId' conflicts with EMAIL_OUTBOX_KEY"
        }
        UserEmailTokenCipherI(
            activeKeyId = activeKeyId,
            activeKeyMaterial = keyMaterial,
            decryptionKeys = previousKeys + (activeKeyId to keyMaterial),
        )
    }
}

private fun DependencyRegistry.registerAccountOutboxDependencies() {
    registerOutboxWorkers()
    registerAccountServices()
}

private fun DependencyRegistry.registerOutboxWorkers() {
    provide<UserEmailOutboxRepository> { UserEmailOutboxRepositoryI(resolve<EmailTokenCipher>()) }
    provide<UserEmailOutboxWorker> {
        UserEmailOutboxWorker(
            repository = resolve<UserEmailOutboxRepository>(),
            tokenCipher = resolve<EmailTokenCipher>(),
            emailService = resolve<EmailService>(),
            tx = resolve<TransactionalRunner>(),
            backgroundScope = resolve<ApplicationBackgroundScope>(),
        )
    }
    provide<UserSecurityDataRetentionPurger> {
        UserSecurityDataRetentionPurger(
            userRepository = resolve<UserRepository>(),
            emailOutboxRepository = resolve<UserEmailOutboxRepository>(),
            tx = resolve<TransactionalRunner>(),
            backgroundScope = resolve<ApplicationBackgroundScope>(),
        )
    }
}

private fun DependencyRegistry.registerAccountServices() {
    provide<SecurityAuditLog> { ExposedSecurityAuditLog() }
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
    provide<UserSessionService> {
        val accountDeletionSyncChangePlanner =
            AccountDeletionSyncChangePlannerI(
                membershipRepository = resolve<CompanyMembershipRepository>(),
                vehicleAssignmentRepository = resolve<VehicleAssignmentRepository>(),
                vehicleRepository = resolve<VehicleRepository>(),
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
        )
    }
    provide<UserService> {
        UserServiceI(
            userRepository = resolve<UserRepository>(),
            passwordService = resolve(),
            tokenManager = resolve(),
            passwordValidator = resolve(),
            emailValidator = resolve(),
            emailOutboxRepository = resolve(),
            appConfig = resolve<AppConfig>(),
            syncService = resolve<SyncService>(),
            tx = resolve<TransactionalRunner>(),
            revocationBus = resolve<SessionRevocationBus>(),
            auditLog = resolve<SecurityAuditLog>(),
            vehicleAssignmentSessionTerminator = resolve<VehicleAssignmentSessionTerminator>(),
            preparedAccountOperations = resolve(),
        )
    }
}

fun Application.configureSessionRevocationRelay() {
    val revocationBus: SessionRevocationBus by dependencies
    val backgroundScope: ApplicationBackgroundScope by dependencies
    revocationBus.startRelay(backgroundScope)
    val userService: UserService by dependencies
    val userServiceImpl = userService as? UserServiceI
    if (userServiceImpl != null) {
        backgroundScope.launch { userServiceImpl.warmUpDummyPasswordHash() }
    }
}

fun Application.configureUserSecurityDataRetentionPurger() {
    val purger: UserSecurityDataRetentionPurger by dependencies
    purger.start()
}

fun Application.configureUserEmailOutboxWorker() {
    val appConfig: AppConfig by dependencies
    val runtimeEnvironment = environment.config.propertyOrNull("ktor.environment")?.getString() ?: "local"
    if (appConfig.email.resendApiKey.isBlank()) {
        check(runtimeEnvironment != PRODUCTION_ENVIRONMENT) {
            "RESEND_API_KEY must be set in production to deliver queued user emails"
        }
        logger.info { "Email outbox worker is idle because RESEND_API_KEY is not configured" }
        return
    }

    val worker: UserEmailOutboxWorker by dependencies
    worker.start()
}
