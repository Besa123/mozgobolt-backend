/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.modules.AppConfig
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.SentryOptions

private const val PRODUCTION_ENVIRONMENT = "production"
private val SENTRY_CONTEXT_TAGS = listOf("requestId", "method", "path")
private val SENSITIVE_MDC_FIELDS = listOf("userId", "deviceId", "userAgent", "remoteHost")

fun Application.configureSentry() {
    val appConfig: AppConfig by dependencies
    if (appConfig.sentry.dsn.isBlank()) return

    val runtimeEnvironment = environment.config.propertyOrNull("ktor.environment")?.getString() ?: "local"

    Sentry.init { options ->
        options.dsn = appConfig.sentry.dsn
        options.environment = runtimeEnvironment
        SENTRY_CONTEXT_TAGS.forEach { options.addContextTag(it) }
        options.isAttachStacktrace = true
        options.isDebug = runtimeEnvironment != PRODUCTION_ENVIRONMENT
        options.beforeSend = SentryOptions.BeforeSendCallback { event, _ -> scrubSentryEvent(event) }
    }
}

private fun scrubSentryEvent(event: SentryEvent): SentryEvent {
    @Suppress("UNCHECKED_CAST")
    (event.contexts["MDC"] as? MutableMap<String, String>)?.let { mdc ->
        SENSITIVE_MDC_FIELDS.forEach(mdc::remove)
    }
    event.request?.let { request ->
        request.headers = null
        request.cookies = null
        request.queryString = null
        request.data = null
        request.envs = null
    }
    event.user?.let { user ->
        user.email = null
        user.ipAddress = null
        user.username = null
    }
    return event
}
