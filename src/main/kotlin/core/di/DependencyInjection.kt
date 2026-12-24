/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.di

import com.auth0.jwt.JWTVerifier
import com.google.auth.oauth2.GoogleCredentials
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.mozgobolt.core.data.email.LoggingEmailService
import com.mozgobolt.core.data.email.ResendEmailService
import com.mozgobolt.core.data.email.ResilientEmailService
import com.mozgobolt.core.data.idempotency.ExposedIdempotencyStore
import com.mozgobolt.core.data.idempotency.IdempotencyRetentionPurger
import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.media.JavaImageSanitizer
import com.mozgobolt.core.data.media.LocalDiskImageStorage
import com.mozgobolt.core.data.media.S3ImageStorage
import com.mozgobolt.core.data.messaging.NoOpMessageRelay
import com.mozgobolt.core.data.messaging.RedisMessageRelay
import com.mozgobolt.core.data.push.FcmPushNotificationSender
import com.mozgobolt.core.data.push.FirebaseFcmMessageSender
import com.mozgobolt.core.data.push.LoggingPushNotificationSender
import com.mozgobolt.core.data.push.ResilientPushNotificationSender
import com.mozgobolt.core.data.security.AesGcmPaginationCursorCodec
import com.mozgobolt.core.data.security.ClamAvVirusScanner
import com.mozgobolt.core.data.security.HibpPasswordBreachCheckerI
import com.mozgobolt.core.data.security.JwtTokenManager
import com.mozgobolt.core.data.security.NoOpVirusScanner
import com.mozgobolt.core.data.security.PasswordServiceImpl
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
import com.mozgobolt.core.domain.messaging.MessageRelay
import com.mozgobolt.core.domain.pagination.PaginationCursorCodec
import com.mozgobolt.core.domain.push.PushNotificationSender
import com.mozgobolt.core.domain.security.PasswordBreachChecker
import com.mozgobolt.core.domain.security.PasswordService
import com.mozgobolt.core.domain.security.TokenManager
import com.mozgobolt.core.domain.security.VirusScanner
import com.mozgobolt.core.domain.validation.EmailValidator
import com.mozgobolt.core.domain.validation.PasswordValidator
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.RuntimeExecutionDispatchers
import com.mozgobolt.core.modules.createDispatchers
import com.mozgobolt.core.modules.metrics.PrometheusMetrics
import com.mozgobolt.core.modules.parsedTokenHmacPreviousKeys
import com.mozgobolt.core.modules.validateForEnvironment
import com.mozgobolt.core.observability.DatabaseRecoveryHealthCollector
import com.mozgobolt.core.observability.DatabaseRecoveryMetrics
import com.mozgobolt.core.observability.MicrometerDatabaseRecoveryMetrics
import com.mozgobolt.core.observability.NoOpDatabaseRecoveryMetrics
import com.mozgobolt.core.resilience.ExternalServiceResiliencePolicies
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.company.di.configureCompanyDependencyInjection
import com.mozgobolt.feature.companyFavorite.di.configureCompanyFavoriteDependencyInjection
import com.mozgobolt.feature.deviceInstallation.di.configureDeviceInstallationDependencyInjection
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

private const val PRODUCTION_ENVIRONMENT = "production"
private const val MILLIS_PER_SECOND = 1_000
private const val FIREBASE_CONNECT_TIMEOUT_MS = 1_000
private const val FIREBASE_READ_TIMEOUT_MS = 3_000
private const val FIREBASE_WRITE_TIMEOUT_MS = 3_000
private val BACKGROUND_SHUTDOWN_TIMEOUT = 4.seconds
private val logger = KotlinLogging.logger {}
internal val MESSAGE_RELAY_ATTRIBUTE = AttributeKey<MessageRelay>("message-relay")

internal data class MaintenanceDataSource(
    val dataSource: HikariDataSource,
)

fun Application.configureDependencyInjection() {
    val appConfig: AppConfig = property("app")
    val runtimeEnvironment = environment.config.propertyOrNull("ktor.environment")?.getString() ?: "local"
    appConfig.validateForEnvironment(runtimeEnvironment)
    val runtimeDispatchers = appConfig.runtimeCapacity.createDispatchers()
    val backgroundScope = ApplicationBackgroundScope()
    val prometheusMetrics = PrometheusMetrics(appConfig.metrics.enabled)
    val resiliencePolicies = ExternalServiceResiliencePolicies.create()
    val createdDatabase = AtomicReference<Database?>()
    val createdMaintenanceDataSource = AtomicReference<HikariDataSource?>()

    // Register before Ktor DI so workers stop and history flushes before DI closes owned resources.
    configureApplicationShutdown(backgroundScope, createdDatabase, createdMaintenanceDataSource)

    configureExternalServiceDependencyInjection(appConfig, runtimeEnvironment, resiliencePolicies)
    configureDatabaseDependencies(
        appConfig = appConfig,
        databaseDispatcher = runtimeDispatchers.database,
        createdDatabase = createdDatabase,
        createdMaintenanceDataSource = createdMaintenanceDataSource,
    )
    configureSecurityDependencies(appConfig, runtimeEnvironment, runtimeDispatchers)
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
    runtimeEnvironment: String,
    runtimeDispatchers: RuntimeExecutionDispatchers,
) {
    val tokenHmacKey =
        secretOrFallback(appConfig.security.tokenHmacKey, "TOKEN_HMAC_KEY", runtimeEnvironment) {
            logger.warn { "TOKEN_HMAC_KEY is not set; using a deterministic non-production fallback" }
            "non-prod-token-hmac-v1:${appConfig.security.passwordPepper}"
        }
    val jwtTokenManager =
        JwtTokenManager.fromConfig(
            jwt = appConfig.jwt,
            tokenHashKey = tokenHmacKey,
            previousTokenHashKeys = appConfig.security.parsedTokenHmacPreviousKeys(),
            runtimeEnvironment = runtimeEnvironment,
        )

    dependencies {
        provide<IdempotencyStore> {
            val fingerprintSecret =
                secretOrFallback(appConfig.security.idempotencyHmacKey, "IDEMPOTENCY_HMAC_KEY", runtimeEnvironment) {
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
                secretOrFallback(appConfig.security.paginationCursorKey, "PAGINATION_CURSOR_KEY", runtimeEnvironment) {
                    "non-prod-pagination-cursor-v1:${appConfig.security.passwordPepper}"
                }
            AesGcmPaginationCursorCodec(masterSecret = masterSecret)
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
        runBlocking {
            val stopped = withTimeoutOrNull(BACKGROUND_SHUTDOWN_TIMEOUT) { backgroundScope.cancelAndJoin() }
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
    runtimeEnvironment: String,
    resiliencePolicies: ExternalServiceResiliencePolicies,
) {
    dependencies {
        registerEmailAndBreachDependencies(appConfig, runtimeEnvironment, resiliencePolicies)
        registerMediaAndPushDependencies(appConfig, runtimeEnvironment, resiliencePolicies)
    }
}

private fun DependencyRegistry.registerEmailAndBreachDependencies(
    appConfig: AppConfig,
    runtimeEnvironment: String,
    resiliencePolicies: ExternalServiceResiliencePolicies,
) {
    provide<PasswordBreachChecker> {
        if (appConfig.security.shouldCheckPasswordBreach) {
            HibpPasswordBreachCheckerI(resilience = resiliencePolicies.passwordBreach)
        } else {
            logger.warn { "Password breach checking is disabled by configuration" }
            PasswordBreachChecker { AppResult.Success(false) }
        }
    }

    provide<EmailService> {
        val baseService =
            when {
                appConfig.email.resendApiKey.isNotBlank() -> {
                    ResendEmailService(appConfig) as EmailService
                }

                runtimeEnvironment == PRODUCTION_ENVIRONMENT -> {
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

private fun DependencyRegistry.registerMediaAndPushDependencies(
    appConfig: AppConfig,
    runtimeEnvironment: String,
    resiliencePolicies: ExternalServiceResiliencePolicies,
) {
    provide<ImageStorage> {
        if (appConfig.objectStorage.enabled) {
            S3ImageStorage(
                client = S3ImageStorage.buildClient(appConfig.objectStorage),
                bucket = appConfig.objectStorage.bucket,
                resilience = resiliencePolicies.s3,
            )
        } else {
            LocalDiskImageStorage(appConfig.media.localStorageDirectory)
        }
    }

    provide<FirebaseAppHandle> {
        firebaseAppFor(appConfig.push.serviceAccountJson)
    }

    provide<VirusScanner> {
        if (appConfig.clamAv.enabled) {
            ClamAvVirusScanner(appConfig.clamAv, resiliencePolicies.clamAv)
        } else {
            NoOpVirusScanner()
        }
    }

    provide<PushNotificationSender> {
        val baseService =
            when {
                appConfig.push.enabled && appConfig.push.serviceAccountJson.isNotBlank() -> {
                    FcmPushNotificationSender(
                        FirebaseFcmMessageSender(resolve<FirebaseAppHandle>().app),
                    )
                }

                appConfig.push.enabled && runtimeEnvironment == PRODUCTION_ENVIRONMENT -> {
                    error(
                        "PUSH_ENABLED is true but FCM_SERVICE_ACCOUNT_JSON is blank in production — " +
                            "refusing to fall back to LoggingPushNotificationSender.",
                    )
                }

                else -> {
                    LoggingPushNotificationSender()
                }
            }

        ResilientPushNotificationSender(baseService, resiliencePolicies.push)
    }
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

internal class FirebaseAppHandle(
    val app: FirebaseApp,
    private val isOwned: Boolean,
) : AutoCloseable {
    override fun close() {
        if (isOwned) app.delete()
    }
}

/**
 * [FirebaseApp.initializeApp] throws if a default-named app already exists — reuse it instead of
 * assuming this provider only ever runs once, since nothing about Ktor DI's `provide { }`
 * contract guarantees that. Only delete an app this provider created.
 */
@Suppress("CommentOverPrivateFunction")
private fun firebaseAppFor(serviceAccountJson: String): FirebaseAppHandle {
    FirebaseApp
        .getApps()
        .firstOrNull { it.name == FirebaseApp.DEFAULT_APP_NAME }
        ?.let { return FirebaseAppHandle(it, isOwned = false) }

    val credentials = GoogleCredentials.fromStream(serviceAccountJson.byteInputStream())
    val options =
        FirebaseOptions
            .builder()
            .setCredentials(credentials)
            .setConnectTimeout(FIREBASE_CONNECT_TIMEOUT_MS)
            .setReadTimeout(FIREBASE_READ_TIMEOUT_MS)
            .setWriteTimeout(FIREBASE_WRITE_TIMEOUT_MS)
            .build()
    return FirebaseAppHandle(FirebaseApp.initializeApp(options), isOwned = true)
}
