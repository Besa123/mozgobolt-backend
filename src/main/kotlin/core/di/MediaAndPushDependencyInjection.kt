/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.di

import com.google.auth.oauth2.GoogleCredentials
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.mozgobolt.core.data.media.LocalDiskImageStorage
import com.mozgobolt.core.data.media.S3ImageStorage
import com.mozgobolt.core.data.push.FcmPushNotificationSender
import com.mozgobolt.core.data.push.FirebaseFcmMessageSender
import com.mozgobolt.core.data.push.LoggingPushNotificationSender
import com.mozgobolt.core.data.push.ResilientPushNotificationSender
import com.mozgobolt.core.data.security.ClamAvVirusScanner
import com.mozgobolt.core.data.security.NoOpVirusScanner
import com.mozgobolt.core.domain.media.ImageStorage
import com.mozgobolt.core.domain.push.PushNotificationSender
import com.mozgobolt.core.domain.security.VirusScanner
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.AppEnvironment
import com.mozgobolt.core.modules.RuntimeExecutionDispatchers
import com.mozgobolt.core.resilience.ExternalServiceResiliencePolicies
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.plugins.di.DependencyRegistry
import java.util.Locale

private const val FIREBASE_CONNECT_TIMEOUT_MS = 1_000
private const val FIREBASE_READ_TIMEOUT_MS = 3_000
private const val FIREBASE_WRITE_TIMEOUT_MS = 3_000
private val logger = KotlinLogging.logger {}

internal fun DependencyRegistry.registerMediaAndPushDependencies(
    appConfig: AppConfig,
    appEnv: AppEnvironment,
    resiliencePolicies: ExternalServiceResiliencePolicies,
    runtimeDispatchers: RuntimeExecutionDispatchers,
) {
    provide<ImageStorage> { createImageStorage(appConfig, appEnv, resiliencePolicies, runtimeDispatchers) }
    provide<FirebaseAppHandle> { firebaseAppFor(appConfig.push.serviceAccountJson) }
    provide<VirusScanner> { createVirusScanner(appConfig, appEnv, resiliencePolicies, runtimeDispatchers) }
    provide<PushNotificationSender> {
        val baseService =
            createBasePushSender(appConfig, appEnv, runtimeDispatchers) { resolve<FirebaseAppHandle>().app }
        ResilientPushNotificationSender(baseService, resiliencePolicies.push)
    }
}

private fun createImageStorage(
    appConfig: AppConfig,
    appEnv: AppEnvironment,
    resiliencePolicies: ExternalServiceResiliencePolicies,
    runtimeDispatchers: RuntimeExecutionDispatchers,
): ImageStorage =
    when {
        appConfig.objectStorage.enabled -> {
            S3ImageStorage(
                client = S3ImageStorage.buildClient(appConfig.objectStorage),
                bucket = appConfig.objectStorage.bucket,
                resilience = resiliencePolicies.s3,
                ioDispatcher = runtimeDispatchers.s3,
                apiCallTimeoutMs = appConfig.objectStorage.apiCallTimeoutMs,
            )
        }

        appEnv.isProductionHardened -> {
            error(
                "OBJECT_STORAGE_ENABLED must be true in ${appEnv.name.lowercase(Locale.ROOT)} — " +
                    "refusing to fall back to LocalDiskImageStorage.",
            )
        }

        else -> {
            if (appEnv == AppEnvironment.LOCAL) {
                logger.warn {
                    "OBJECT_STORAGE_ENABLED is false; using LocalDiskImageStorage in local environment"
                }
            }
            LocalDiskImageStorage(appConfig.media.localStorageDirectory)
        }
    }

private fun createVirusScanner(
    appConfig: AppConfig,
    appEnv: AppEnvironment,
    resiliencePolicies: ExternalServiceResiliencePolicies,
    runtimeDispatchers: RuntimeExecutionDispatchers,
): VirusScanner =
    when {
        appConfig.clamAv.enabled -> {
            ClamAvVirusScanner(appConfig.clamAv, resiliencePolicies.clamAv, runtimeDispatchers.clamAv)
        }

        appEnv.isProductionHardened -> {
            error(
                "CLAMAV_ENABLED must be true in ${appEnv.name.lowercase(Locale.ROOT)} — " +
                    "refusing to fall back to NoOpVirusScanner.",
            )
        }

        else -> {
            if (appEnv == AppEnvironment.LOCAL) {
                logger.warn {
                    "CLAMAV_ENABLED is false; using NoOpVirusScanner in local environment"
                }
            }
            NoOpVirusScanner()
        }
    }

private inline fun createBasePushSender(
    appConfig: AppConfig,
    appEnv: AppEnvironment,
    runtimeDispatchers: RuntimeExecutionDispatchers,
    firebaseApp: () -> FirebaseApp,
): PushNotificationSender =
    when {
        appConfig.push.enabled && appConfig.push.serviceAccountJson.isNotBlank() -> {
            FcmPushNotificationSender(FirebaseFcmMessageSender(firebaseApp()), runtimeDispatchers.push)
        }

        appConfig.push.enabled && appEnv.isProductionHardened -> {
            error(
                "PUSH_ENABLED is true but FCM_SERVICE_ACCOUNT_JSON is blank in production — " +
                    "refusing to fall back to LoggingPushNotificationSender.",
            )
        }

        else -> {
            LoggingPushNotificationSender()
        }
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
