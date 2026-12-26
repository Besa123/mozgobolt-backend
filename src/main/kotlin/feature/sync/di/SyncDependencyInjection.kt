/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.di

import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.RuntimeExecutionDispatchers
import com.mozgobolt.core.modules.effectiveDirectUrl
import com.mozgobolt.core.modules.plugin.exemptFromRequestTimeout
import com.mozgobolt.core.resilience.ExternalServiceResiliencePolicies
import com.mozgobolt.core.routing.API_V1_PREFIX
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.deviceInstallation.domain.DeviceInstallationService
import com.mozgobolt.feature.sync.data.DisabledPubNubSyncService
import com.mozgobolt.feature.sync.data.PubNubSdkSyncClient
import com.mozgobolt.feature.sync.data.PubNubSyncServiceI
import com.mozgobolt.feature.sync.data.repository.SyncHintOutboxRepositoryI
import com.mozgobolt.feature.sync.data.repository.SyncRepositoryI
import com.mozgobolt.feature.sync.domain.PubNubSyncService
import com.mozgobolt.feature.sync.domain.SyncEventHub
import com.mozgobolt.feature.sync.domain.SyncHintOutboxRepository
import com.mozgobolt.feature.sync.domain.SyncHintTransport
import com.mozgobolt.feature.sync.domain.SyncRepository
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncHintDeliveryTarget
import com.mozgobolt.feature.sync.routing.SYNC_LIVE_PATH
import com.mozgobolt.feature.sync.service.FcmSyncHintTransport
import com.mozgobolt.feature.sync.service.InMemorySyncEventHub
import com.mozgobolt.feature.sync.service.PostgresNotifyListener
import com.mozgobolt.feature.sync.service.SyncEventRetentionPurger
import com.mozgobolt.feature.sync.service.SyncHintOutboxWorker
import com.mozgobolt.feature.sync.service.SyncServiceI
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.provide
import io.ktor.server.plugins.di.resolve
import kotlin.time.Duration.Companion.days

fun Application.configureSyncDependencyInjection() {
    exemptFromRequestTimeout("$API_V1_PREFIX$SYNC_LIVE_PATH")

    dependencies {
        provide<SyncRepository> { SyncRepositoryI() }
        provide<SyncHintOutboxRepository> { SyncHintOutboxRepositoryI() }
        provide<SyncEventHub> { InMemorySyncEventHub() }
        provide<SyncService> {
            SyncServiceI(
                syncRepository = resolve<SyncRepository>(),
                tx = resolve(),
                syncHintOutboxRepository = resolve<SyncHintOutboxRepository>(),
                syncHintDeliveryTargets = resolve<AppConfig>().syncHintDeliveryTargets(),
            )
        }
        provide<SyncEventRetentionPurger> {
            SyncEventRetentionPurger(
                repository = resolve<SyncRepository>(),
                tx = resolve(),
                backgroundScope = resolve<ApplicationBackgroundScope>(),
                retentionPeriod = resolve<AppConfig>().retention.syncEventsRetentionDays.days,
                legalHoldChecker = resolve<LegalHoldChecker>(),
            )
        }
        provide<PostgresNotifyListener> {
            val appConfig = resolve<AppConfig>()
            PostgresNotifyListener(
                dbUrl = appConfig.database.effectiveDirectUrl(),
                dbUser = appConfig.database.user,
                dbPassword = appConfig.database.password,
                syncEventHub = resolve<SyncEventHub>(),
                backgroundScope = resolve<ApplicationBackgroundScope>(),
                wakeOutbox = resolve<SyncHintOutboxWorker>()::wake,
                ioDispatcher = resolve<RuntimeExecutionDispatchers>().notifyListener,
            )
        }
    }

    configureSyncHintTransportDependencies()
}

private fun Application.configureSyncHintTransportDependencies() {
    dependencies {
        provide<PubNubSyncService> {
            val config = resolve<AppConfig>().pubNub
            if (config.enabled) {
                PubNubSyncServiceI(
                    config = config,
                    client =
                        PubNubSdkSyncClient.create(
                            config = config,
                            ioDispatcher = resolve<RuntimeExecutionDispatchers>().pubNub,
                        ),
                    resilience = resolve<ExternalServiceResiliencePolicies>().pubNub,
                )
            } else {
                DisabledPubNubSyncService()
            }
        }
        provide<SyncHintOutboxWorker> {
            SyncHintOutboxWorker(
                repository = resolve<SyncHintOutboxRepository>(),
                tx = resolve(),
                transports =
                    resolve<AppConfig>().syncHintTransports(
                        fcmDeviceService = resolve<DeviceInstallationService>(),
                        pubNubSyncService = resolve<PubNubSyncService>(),
                    ),
                backgroundScope = resolve<ApplicationBackgroundScope>(),
            )
        }
    }
}

private fun AppConfig.syncHintDeliveryTargets(): Set<SyncHintDeliveryTarget> =
    buildSet {
        if (push.enabled && push.serviceAccountJson.isNotBlank()) add(SyncHintDeliveryTarget.FCM)
        if (pubNub.enabled) add(SyncHintDeliveryTarget.PUBNUB)
    }

private fun AppConfig.syncHintTransports(
    fcmDeviceService: DeviceInstallationService,
    pubNubSyncService: PubNubSyncService,
): List<SyncHintTransport> =
    buildList {
        if (push.enabled && push.serviceAccountJson.isNotBlank()) {
            add(FcmSyncHintTransport(fcmDeviceService))
        }
        if (pubNubSyncService.enabled) add(pubNubSyncService)
    }

fun Application.configureSyncEventListener() {
    val listener: PostgresNotifyListener by dependencies
    val outboxWorker: SyncHintOutboxWorker by dependencies
    val pubNubSyncService: PubNubSyncService by dependencies
    outboxWorker.start()
    listener.start()
    monitor.subscribe(ApplicationStopped) {
        listener.stop()
        outboxWorker.stop()
        pubNubSyncService.close()
    }
}

fun Application.configureSyncEventRetentionPurger() {
    val purger: SyncEventRetentionPurger by dependencies
    purger.start()
}
