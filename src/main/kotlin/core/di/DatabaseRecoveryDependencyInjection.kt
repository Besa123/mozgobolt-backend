/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.di

import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.observability.DatabaseRecoveryHealthCollector
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.plugins.di.dependencies

/** Starts the PostgreSQL WAL-freshness sampler; a no-op when metrics are disabled. */
fun Application.configureDatabaseRecoveryHealthCollector() {
    val appConfig: AppConfig by dependencies
    if (!appConfig.metrics.enabled) return
    val collector: DatabaseRecoveryHealthCollector by dependencies
    monitor.subscribe(ApplicationStopping) { collector.stop() }
    collector.start()
}
