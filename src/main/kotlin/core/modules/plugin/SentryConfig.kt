/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.AppEnvironment
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.SentryOptions
import java.util.Locale

private val SENTRY_CONTEXT_TAGS = listOf("requestId", "method", "path")
private val SENSITIVE_MDC_FIELDS = listOf("userId", "deviceId", "userAgent", "remoteHost")

fun Application.configureSentry() {
    val appConfig: AppConfig by dependencies
    if (appConfig.sentry.dsn.isBlank()) return

    val configuredEnvironment =
        environment.config
            .propertyOrNull("ktor.environment")
            ?.run { getString().trim() }
            .orEmpty()
    val appEnv = AppEnvironment.from(configuredEnvironment)

    Sentry.init { options ->
        options.dsn = appConfig.sentry.dsn
        options.environment = configuredEnvironment.ifBlank { appEnv.name.lowercase(Locale.ROOT) }
        SENTRY_CONTEXT_TAGS.forEach { options.addContextTag(it) }
        options.isAttachStacktrace = true
        options.isDebug = appEnv.isLocalOrTest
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
