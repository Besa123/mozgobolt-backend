/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.di

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.domain.email.EmailService
import com.mozgobolt.core.domain.security.AccessTokenSessionValidator
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.AppEnvironment
import com.mozgobolt.core.modules.appEnvironment
import com.mozgobolt.core.modules.metrics.PrometheusMetrics
import com.mozgobolt.core.modules.parsedEmailOutboxPreviousKeys
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.compliance.domain.UserRestrictionChecker
import com.mozgobolt.feature.user.data.repository.UserEmailOutboxRepositoryI
import com.mozgobolt.feature.user.data.repository.UserPrivacyRestrictionRepositoryI
import com.mozgobolt.feature.user.data.repository.UserRepositoryI
import com.mozgobolt.feature.user.data.security.UserEmailTokenCipherI
import com.mozgobolt.feature.user.domain.AuthJourneyMetrics
import com.mozgobolt.feature.user.domain.EmailTokenCipher
import com.mozgobolt.feature.user.domain.NoOpAuthJourneyMetrics
import com.mozgobolt.feature.user.domain.UserEmailOutboxRepository
import com.mozgobolt.feature.user.domain.UserPrivacyRestrictionRepository
import com.mozgobolt.feature.user.domain.UserRepository
import com.mozgobolt.feature.user.domain.UserService
import com.mozgobolt.feature.user.routing.AuthJourneyMetricsPlugin
import com.mozgobolt.feature.user.service.AccessTokenSessionValidatorI
import com.mozgobolt.feature.user.service.MicrometerAuthJourneyMetrics
import com.mozgobolt.feature.user.service.SessionRevocationBus
import com.mozgobolt.feature.user.service.UserEmailOutboxWorker
import com.mozgobolt.feature.user.service.UserSecurityDataRetentionPurger
import com.mozgobolt.feature.user.service.UserServiceI
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.di.DependencyRegistry
import io.ktor.server.plugins.di.dependencies
import kotlinx.coroutines.launch

private val logger = KotlinLogging.logger {}

fun Application.configureAuthDependencyInjection() {
    val appEnv = appEnvironment()
    dependencies {
        registerSessionValidatorDependencies()
        registerEmailCipherDependency(appEnv = appEnv)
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
    provide<UserPrivacyRestrictionRepository> { UserPrivacyRestrictionRepositoryI() }
    provide<UserRestrictionChecker> {
        val restrictionRepository = resolve<UserPrivacyRestrictionRepository>()
        val tx = resolve<TransactionalRunner>()
        object : UserRestrictionChecker {
            override suspend fun isProcessingRestricted(userId: Long): Boolean =
                tx.transactional { restrictionRepository.isProcessingRestricted(userId) }

            override suspend fun findRestrictedUserIds(userIds: Set<Long>): Set<Long> =
                if (userIds.isEmpty()) {
                    emptySet()
                } else {
                    tx.transactional { restrictionRepository.findRestrictedUserIds(userIds) }
                }
        }
    }
    provide<SessionRevocationBus> { SessionRevocationBus(resolve()) }
    provide<AccessTokenSessionValidator> {
        AccessTokenSessionValidatorI(
            userRepository = resolve<UserRepository>(),
            tx = resolve<TransactionalRunner>(),
            revocationBus = resolve<SessionRevocationBus>(),
        )
    }
}

private fun DependencyRegistry.registerEmailCipherDependency(appEnv: AppEnvironment) {
    provide<EmailTokenCipher> {
        val security = resolve<AppConfig>().security
        val configured = security.emailOutboxKey.takeIf(String::isNotBlank)
        val keyMaterial =
            when {
                configured != null -> {
                    configured
                }

                appEnv.isProductionHardened -> {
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
            legalHoldChecker = resolve<LegalHoldChecker>(),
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
    val appEnv = appEnvironment()
    if (appConfig.email.resendApiKey.isBlank()) {
        check(!appEnv.isProductionHardened) {
            "RESEND_API_KEY must be set in production to deliver queued user emails"
        }
        logger.info { "Email outbox worker is idle because RESEND_API_KEY is not configured" }
        return
    }

    val worker: UserEmailOutboxWorker by dependencies
    worker.start()
}
