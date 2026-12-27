/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.di

import com.auth0.jwt.JWTVerifier
import com.mozgobolt.core.data.email.LoggingEmailService
import com.mozgobolt.core.data.email.ResendEmailService
import com.mozgobolt.core.data.email.ResilientEmailService
import com.mozgobolt.core.data.idempotency.ExposedIdempotencyStore
import com.mozgobolt.core.data.idempotency.IdempotencyRetentionPurger
import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.media.JavaImageSanitizer
import com.mozgobolt.core.data.media.MediaDeletionOutboxRepositoryI
import com.mozgobolt.core.data.media.MediaDeletionOutboxWorker
import com.mozgobolt.core.data.messaging.NoOpMessageRelay
import com.mozgobolt.core.data.messaging.RedisMessageRelay
import com.mozgobolt.core.data.security.AesGcmPaginationCursorCodec
import com.mozgobolt.core.data.security.DpopProofVerifier
import com.mozgobolt.core.data.security.HibpPasswordBreachCheckerI
import com.mozgobolt.core.data.security.InMemoryDpopReplayCache
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.data.security.PasswordServiceImpl
import com.mozgobolt.core.data.security.TotpSecretCipherI
import com.mozgobolt.core.data.validator.StandardEmailValidator
import com.mozgobolt.core.data.validator.StandardPasswordValidator
import com.mozgobolt.core.database.DatabaseFactory.createDatabase
import com.mozgobolt.core.database.DatabaseFactory.createHikariDataSource
import com.mozgobolt.core.database.DatabaseFactory.createMaintenanceDataSource
import com.mozgobolt.core.database.ExposedTransactionalRunner
import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.toSessionTimeouts
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.email.EmailService
import com.mozgobolt.core.domain.media.ImageSanitizer
import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.media.MediaDeletionOutboxRepository
import com.mozgobolt.core.domain.messaging.MessageRelay
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.security.DpopReplayCache
import com.mozgobolt.core.domain.security.DpopReplayResult
import com.mozgobolt.core.domain.security.DpopVerifier
import com.mozgobolt.core.domain.security.PasswordBreachChecker
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.core.domain.security.TotpSecretCipher
import com.mozgobolt.core.domain.validation.EmailValidator
import com.mozgobolt.core.domain.validation.PasswordValidator
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.AppEnvironment
import com.mozgobolt.core.modules.RuntimeExecutionDispatchers
import com.mozgobolt.core.modules.appEnvironment
import com.mozgobolt.core.modules.createDispatchers
import com.mozgobolt.core.modules.metrics.PrometheusMetrics
import com.mozgobolt.core.modules.parsedTokenHmacPreviousKeys
import com.mozgobolt.core.modules.parsedTotpPreviousKeys
import com.mozgobolt.core.modules.plugin.DPOP_REPLAY_CACHE_ATTRIBUTE
import com.mozgobolt.core.modules.validateForEnvironment
import com.mozgobolt.core.observability.DatabaseRecoveryHealthCollector
import com.mozgobolt.core.observability.DatabaseRecoveryMetrics
import com.mozgobolt.core.observability.MicrometerDatabaseRecoveryMetrics
import com.mozgobolt.core.observability.NoOpDatabaseRecoveryMetrics
import com.mozgobolt.core.resilience.ExternalServiceResiliencePolicies
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.company.di.configureCompanyDependencyInjection
import com.mozgobolt.feature.companyFavorite.di.configureCompanyFavoriteDependencyInjection
import com.mozgobolt.feature.compliance.di.configureComplianceDependencyInjection
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.deviceInstallation.di.configureDeviceInstallationDependencyInjection
import com.mozgobolt.feature.moderation.di.configureModerationDependencyInjection
import com.mozgobolt.feature.proximityNotification.di.ASYNC_PROXIMITY_ALERT_DISPATCHER_ATTRIBUTE
import com.mozgobolt.feature.proximityNotification.di.configureProximityNotificationDependencyInjection
import com.mozgobolt.feature.savedLocation.di.configureSavedLocationDependencyInjection
import com.mozgobolt.feature.sync.di.configureSyncDependencyInjection
import com.mozgobolt.feature.user.di.configureAuthDependencyInjection
import com.mozgobolt.feature.vehicle.di.configureVehicleDependencyInjection
import com.mozgobolt.feature.vehicleAssignment.di.configureVehicleAssignmentDependencyInjection
import com.mozgobolt.feature.vehiclePing.di.configureVehiclePingDependencyInjection
import com.mozgobolt.feature.vehicleTracking.di.configureVehicleTrackingDependencyInjection
import com.zaxxer.hikari.HikariDataSource
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.config.property
import io.ktor.server.plugins.di.DependencyRegistry
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.provide
import io.ktor.util.AttributeKey
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

private const val MILLIS_PER_SECOND = 1_000
private val BACKGROUND_SHUTDOWN_TIMEOUT = 15.seconds
private val logger = KotlinLogging.logger {}
internal val MESSAGE_RELAY_ATTRIBUTE = AttributeKey<MessageRelay>("message-relay")

internal data class MaintenanceDataSource(
    val dataSource: HikariDataSource,
)

fun Application.configureDependencyInjection() {
    val appConfig: AppConfig = property("app")
    val appEnv = appEnvironment()
    val environmentProperty = environment.config.propertyOrNull("ktor.environment")
    val rawEnvironment = environmentProperty?.getString().orEmpty()
    appConfig.validateForEnvironment(rawEnvironment)
    val runtimeDispatchers = appConfig.runtimeCapacity.createDispatchers()
    val backgroundScope = ApplicationBackgroundScope()
    val prometheusMetrics = PrometheusMetrics(appConfig.metrics.enabled)
    val resiliencePolicies = ExternalServiceResiliencePolicies.create()
    val createdDatabase = AtomicReference<Database?>()
    val createdMaintenanceDataSource = AtomicReference<HikariDataSource?>()

    // Register before Ktor DI so workers stop and history flushes before DI closes owned resources.
    configureApplicationShutdown(backgroundScope, createdDatabase, createdMaintenanceDataSource)

    configureExternalServiceDependencyInjection(appConfig, appEnv, resiliencePolicies, runtimeDispatchers)
    configureDatabaseDependencies(
        appConfig = appConfig,
        databaseDispatcher = runtimeDispatchers.database,
        createdDatabase = createdDatabase,
        createdMaintenanceDataSource = createdMaintenanceDataSource,
    )
    configureSecurityDependencies(appConfig, appEnv, rawEnvironment, runtimeDispatchers)
    configureDpopAndTotpDependencies(appConfig, appEnv)
    configureSecurityAuditDependencyInjection(appConfig)
    configureCorePlatformDependencies(
        appConfig = appConfig,
        backgroundScope = backgroundScope,
        prometheusMetrics = prometheusMetrics,
        resiliencePolicies = resiliencePolicies,
        runtimeDispatchers = runtimeDispatchers,
    )

    configureAuthDependencyInjection()
    configureSyncDependencyInjection()
    configureCompanyDependencyInjection()
    configureCompanyFavoriteDependencyInjection()
    configureComplianceDependencyInjection()
    configureModerationDependencyInjection()
    configureSavedLocationDependencyInjection()
    configureVehicleDependencyInjection()
    configureVehicleAssignmentDependencyInjection()
    configureDeviceInstallationDependencyInjection()
    configureProximityNotificationDependencyInjection()
    configureVehicleTrackingDependencyInjection()
    configureVehiclePingDependencyInjection()
}

private fun Application.configureCorePlatformDependencies(
    appConfig: AppConfig,
    backgroundScope: ApplicationBackgroundScope,
    prometheusMetrics: PrometheusMetrics,
    resiliencePolicies: ExternalServiceResiliencePolicies,
    runtimeDispatchers: RuntimeExecutionDispatchers,
) {
    dependencies {
        provide<AppConfig> { appConfig }
        provide<ApplicationBackgroundScope> { backgroundScope }
        provide<RuntimeExecutionDispatchers> { runtimeDispatchers }
        provide<PrometheusMetrics> { prometheusMetrics }
        provide<ExternalServiceResiliencePolicies> { resiliencePolicies }
        provide<DatabaseRecoveryMetrics> {
            resolve<PrometheusMetrics>().registry?.let(::MicrometerDatabaseRecoveryMetrics)
                ?: NoOpDatabaseRecoveryMetrics
        }
        provide<DatabaseRecoveryHealthCollector> {
            DatabaseRecoveryHealthCollector(
                dataSource = resolve<DataSource>(),
                metrics = resolve<DatabaseRecoveryMetrics>(),
                backgroundScope = resolve<ApplicationBackgroundScope>(),
                databaseDispatcher = runtimeDispatchers.database,
            )
        }
        provide<ImageSanitizer> { JavaImageSanitizer(appConfig.media, runtimeDispatchers.imageProcessing) }
        provide<MediaDeletionOutboxRepository> { MediaDeletionOutboxRepositoryI() }
        provide<MediaDeletionOutboxWorker> {
            MediaDeletionOutboxWorker(
                outbox = resolve<MediaDeletionOutboxRepository>(),
                imageStorage = resolve<ImageStorage>(),
                tx = resolve<TransactionalRunner>(),
                backgroundScope = resolve<ApplicationBackgroundScope>(),
            )
        }
        provide<MessageRelay> {
            appConfig.redis.url
                .takeIf { it.isNotBlank() }
                ?.let { RedisMessageRelay(it) }
                ?: NoOpMessageRelay()
        }
    }
}

private fun Application.configureSecurityDependencies(
    appConfig: AppConfig,
    appEnv: AppEnvironment,
    rawEnvironment: String,
    runtimeDispatchers: RuntimeExecutionDispatchers,
) {
    val tokenHmacKey =
        secretOrFallback(appConfig.security.tokenHmacKey, "TOKEN_HMAC_KEY", appEnv) {
            logger.warn { "TOKEN_HMAC_KEY is not set; using a deterministic non-production fallback" }
            "non-prod-token-hmac-v1:${appConfig.security.passwordPepper}"
        }
    val jwtTokenManager =
        JwtTokenManager.fromConfig(
            jwt = appConfig.jwt,
            tokenHashKey = tokenHmacKey,
            previousTokenHashKeys = appConfig.security.parsedTokenHmacPreviousKeys(),
            runtimeEnvironment = rawEnvironment,
        )

    dependencies {
        provide<IdempotencyStore> {
            val fingerprintSecret =
                secretOrFallback(appConfig.security.idempotencyHmacKey, "IDEMPOTENCY_HMAC_KEY", appEnv) {
                    "non-prod-idempotency-v1:${appConfig.security.passwordPepper}"
                }
            ExposedIdempotencyStore(
                database = resolve(),
                fingerprintSecret = fingerprintSecret,
                transactionDispatcher = runtimeDispatchers.database,
                sessionTimeouts = appConfig.database.toSessionTimeouts(),
            )
        }
        provide<IdempotencyRetentionPurger> {
            IdempotencyRetentionPurger(
                store = resolve<IdempotencyStore>(),
                backgroundScope = resolve<ApplicationBackgroundScope>(),
                legalHoldChecker = resolve<LegalHoldChecker>(),
            )
        }
        provide<PasswordValidator> { StandardPasswordValidator(resolve<PasswordBreachChecker>()) }
        provide<EmailValidator>(::StandardEmailValidator)
        provide<PasswordService> {
            PasswordServiceImpl(
                pepper = appConfig.security.passwordPepper,
                hashingDispatcher = runtimeDispatchers.passwordHashing,
            )
        }
        provide<TokenManager> { jwtTokenManager }
        provide<JWTVerifier> { jwtTokenManager.accessTokenVerifier }
        provide<PaginationCursorCodec> {
            val masterSecret =
                secretOrFallback(appConfig.security.paginationCursorKey, "PAGINATION_CURSOR_KEY", appEnv) {
                    "non-prod-pagination-cursor-v1:${appConfig.security.passwordPepper}"
                }
            AesGcmPaginationCursorCodec(masterSecret = masterSecret)
        }
    }
}

private fun Application.configureDpopAndTotpDependencies(
    appConfig: AppConfig,
    appEnv: AppEnvironment,
) {
    val appAttributes = attributes
    dependencies {
        provide<DpopReplayCache> {
            appAttributes.getOrNull(DPOP_REPLAY_CACHE_ATTRIBUTE)
                ?: if (appConfig.redis.url.isNotBlank()) {
                    DpopReplayCache { jkt, jti, ttl ->
                        require(jkt.isNotBlank()) { "DPoP JWK thumbprint must not be blank" }
                        require(jti.isNotBlank()) { "DPoP jti must not be blank" }
                        require(ttl > kotlin.time.Duration.ZERO) { "DPoP replay TTL must be positive" }
                        DpopReplayResult.StoreUnavailable
                    }
                } else {
                    InMemoryDpopReplayCache()
                }
        }
        provide<DpopVerifier> {
            DpopProofVerifier(replayCache = resolve<DpopReplayCache>())
        }
        provide<TotpSecretCipher> {
            val security = appConfig.security
            val keyMaterial =
                secretOrFallback(security.totpEncryptionKey, "TOTP_ENCRYPTION_KEY", appEnv) {
                    logger.warn { "TOTP_ENCRYPTION_KEY is not set; using a deterministic non-production key" }
                    "non-prod-totp-encryption-v1:${security.passwordPepper}"
                }
            TotpSecretCipherI(
                activeKeyId = security.totpEncryptionKeyId,
                activeKeyMaterial = keyMaterial,
                previousKeys = security.parsedTotpPreviousKeys(),
            )
        }
    }
}

private fun Application.configureDatabaseDependencies(
    appConfig: AppConfig,
    databaseDispatcher: kotlinx.coroutines.CoroutineDispatcher,
    createdDatabase: AtomicReference<Database?>,
    createdMaintenanceDataSource: AtomicReference<HikariDataSource?>,
) {
    dependencies {
        provide<DataSource> {
            createHikariDataSource(
                config = appConfig.database,
                poolSize = appConfig.runtimeCapacity.databasePoolSize,
            )
        }
        provide<MaintenanceDataSource> {
            MaintenanceDataSource(
                createMaintenanceDataSource(appConfig.database).also(createdMaintenanceDataSource::set),
            )
        }

        provide<Database> {
            val queryTimeoutSeconds =
                ((appConfig.database.statementTimeoutMs + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND)
                    .coerceAtLeast(1)
            createDatabase(
                dataSource = resolve(),
                queryTimeoutSeconds = queryTimeoutSeconds,
            ).also(createdDatabase::set)
        }
        provide<TransactionalRunner> {
            ExposedTransactionalRunner(
                database = resolve(),
                databaseDispatcher = databaseDispatcher,
                sessionTimeouts = appConfig.database.toSessionTimeouts(),
            )
        }
    }
}

private fun Application.configureApplicationShutdown(
    backgroundScope: ApplicationBackgroundScope,
    createdDatabase: AtomicReference<Database?>,
    createdMaintenanceDataSource: AtomicReference<HikariDataSource?>,
) {
    monitor.subscribe(ApplicationStopping) {
        attributes.getOrNull(APP_LIFECYCLE_ATTRIBUTE)?.markDraining()
        val proximityDispatcher = attributes.getOrNull(ASYNC_PROXIMITY_ALERT_DISPATCHER_ATTRIBUTE)
        runBlocking {
            val stopped =
                withTimeoutOrNull(BACKGROUND_SHUTDOWN_TIMEOUT) {
                    proximityDispatcher?.drainAndStop()
                    backgroundScope.cancelAndJoin()
                }
            if (stopped == null) logger.error { "Background workers did not stop before the shutdown timeout" }
        }
    }
    monitor.subscribe(ApplicationStopped) {
        createdDatabase.getAndSet(null)?.let(TransactionManager::closeAndUnregister)
        createdMaintenanceDataSource.getAndSet(null)?.close()
    }
}

private fun Application.configureExternalServiceDependencyInjection(
    appConfig: AppConfig,
    appEnv: AppEnvironment,
    resiliencePolicies: ExternalServiceResiliencePolicies,
    runtimeDispatchers: RuntimeExecutionDispatchers,
) {
    dependencies {
        registerEmailAndBreachDependencies(appConfig, appEnv, resiliencePolicies, runtimeDispatchers)
        registerMediaAndPushDependencies(appConfig, appEnv, resiliencePolicies, runtimeDispatchers)
    }
}

private fun DependencyRegistry.registerEmailAndBreachDependencies(
    appConfig: AppConfig,
    appEnv: AppEnvironment,
    resiliencePolicies: ExternalServiceResiliencePolicies,
    runtimeDispatchers: RuntimeExecutionDispatchers,
) {
    provide<PasswordBreachChecker> {
        if (appConfig.security.shouldCheckPasswordBreach) {
            HibpPasswordBreachCheckerI(
                resilience = resiliencePolicies.passwordBreach,
                ioDispatcher = runtimeDispatchers.passwordBreach,
            )
        } else {
            logger.warn { "Password breach checking is disabled by configuration" }
            PasswordBreachChecker { AppResult.Success(false) }
        }
    }

    provide<EmailService> {
        val baseService =
            when {
                appConfig.email.resendApiKey.isNotBlank() -> {
                    ResendEmailService(appConfig, runtimeDispatchers.email) as EmailService
                }

                appEnv.isProductionHardened -> {
                    error(
                        "RESEND_API_KEY must be set in production — refusing to use the " +
                            "development-only no-delivery email service.",
                    )
                }

                else -> {
                    LoggingEmailService() as EmailService
                }
            }

        ResilientEmailService(baseService, resiliencePolicies.email)
    }
}

fun Application.configureMediaDeletionOutboxWorker() {
    val worker: MediaDeletionOutboxWorker by dependencies
    worker.start()
}

fun Application.configureIdempotencyRetentionPurger() {
    val purger: IdempotencyRetentionPurger by dependencies
    purger.start()
}

/**
 * Started before any hub that relays through it (see `Application.rootModule`'s call order) so a
 * hub's own [MessageRelay.subscribe] call always has an already-connected relay underneath it.
 */
fun Application.configureMessageRelay() {
    val relay: MessageRelay by dependencies
    relay.start()
    attributes.put(MESSAGE_RELAY_ATTRIBUTE, relay)
}
