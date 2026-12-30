/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.AppEnvironment
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.sentry.Breadcrumb
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.SentryOptions
import java.util.Locale

private const val REDACTED = "[REDACTED]"
private val SENTRY_CONTEXT_TAGS = listOf("requestId", "method")
private val SENSITIVE_KEYS =
    setOf(
        "userid",
        "deviceid",
        "useragent",
        "remotehost",
        "remoteaddr",
        "xforwardedfor",
        "authorization",
        "cookie",
        "setcookie",
        "token",
        "refreshtoken",
        "accesstoken",
        "idtoken",
        "password",
        "secret",
        "clientsecret",
        "apikey",
        "xapikey",
        "email",
        "ip",
        "phone",
        "sessionid",
        "csrf",
        "xcsrftoken",
        "latitude",
        "longitude",
        "licenseplate",
        "vehicleid",
        "assignmentid",
        "companyid",
        "installationid",
        "coordinates",
    )
private val AUTH_HEADER_TOKEN_REGEX = Regex("""(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]+""")
private val JWT_REGEX = Regex("""\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+(?:\.[A-Za-z0-9_-]*)?""")
private val EMAIL_REGEX = Regex("""(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]++@[A-Za-z0-9.-]{1,253}\.[A-Za-z]{2,24}""")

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
        options.beforeBreadcrumb =
            SentryOptions.BeforeBreadcrumbCallback { breadcrumb, _ ->
                scrubSentryBreadcrumb(breadcrumb)
            }
    }
}

internal fun scrubSentryEvent(event: SentryEvent): SentryEvent {
    scrubAllContexts(event)
    scrubRequestAndUser(event)
    scrubMessageAndExceptions(event)
    scrubExtrasAndTags(event)
    return event
}

internal fun scrubSentryBreadcrumb(breadcrumb: Breadcrumb): Breadcrumb {
    breadcrumb.message = breadcrumb.message?.let(::scrubSensitiveText)
    val entries = breadcrumb.data.entries.toList()
    entries.forEach { (key, value) ->
        when {
            key.isSensitiveKey() -> {
                breadcrumb.removeData(key)
            }

            key.equals("url", ignoreCase = true) && value is String -> {
                breadcrumb.setData(key, scrubSensitiveText(value.substringBefore('?').substringBefore('#')))
            }

            else -> {
                breadcrumb.setData(key, scrubValue(value))
            }
        }
    }
    return breadcrumb
}

private fun scrubAllContexts(event: SentryEvent) {
    for (contextKey in event.contexts.keys().toList()) {
        val contextValue = event.contexts[contextKey]
        when {
            contextKey.isSensitiveKey() -> event.contexts.remove(contextKey)
            contextValue is Map<*, *> -> event.contexts[contextKey] = scrubMap(contextValue)
        }
    }
}

private fun scrubRequestAndUser(event: SentryEvent) {
    event.serverName = null
    event.request?.let { request ->
        request.headers = null
        request.cookies = null
        request.queryString = null
        request.fragment = null
        request.data = null
        request.envs = null
        request.others = null
        request.url =
            request.url?.run {
                scrubSensitiveText(substringBefore('?').substringBefore('#'))
            }
    }
    event.user?.let { user ->
        user.id = null
        user.email = null
        user.ipAddress = null
        user.username = null
        @Suppress("DEPRECATION")
        user.name = null
        user.geo = null
        user.data = null
    }
}

private fun scrubMessageAndExceptions(event: SentryEvent) {
    event.message?.let { msg ->
        msg.formatted = msg.formatted?.let(::scrubSensitiveText)
        msg.message = msg.message?.let(::scrubSensitiveText)
        msg.params = msg.params?.map(::scrubSensitiveText)
    }
    event.exceptions?.forEach { exception ->
        exception.value = exception.value?.let(::scrubSensitiveText)
    }
    event.breadcrumbs?.forEach(::scrubSentryBreadcrumb)
}

private fun scrubExtrasAndTags(event: SentryEvent) {
    event.extras?.let { existingExtras ->
        event.extras =
            existingExtras
                .filterKeys { !it.isSensitiveKey() }
                .mapValuesTo(HashMap(existingExtras.size)) { (_, value) -> scrubValue(value) }
    }
    event.tags?.let { existingTags ->
        event.tags =
            existingTags
                .filterKeys { !it.equals("path", ignoreCase = true) && !it.isSensitiveKey() }
                .mapValuesTo(HashMap(existingTags.size)) { (_, value) -> scrubSensitiveText(value) }
    }
}

private fun scrubValue(value: Any?): Any? =
    when (value) {
        is String -> scrubSensitiveText(value)
        is Map<*, *> -> scrubMap(value)
        is Iterable<*> -> value.map(::scrubValue)
        is Array<*> -> value.map(::scrubValue)
        else -> value
    }

private fun scrubMap(source: Map<*, *>): Map<String, Any?> =
    buildMap(source.size) {
        source.forEach { (rawKey, rawValue) ->
            val key = rawKey?.toString()
            if (key != null && !key.isSensitiveKey()) {
                put(key, scrubValue(rawValue))
            }
        }
    }

private fun scrubSensitiveText(text: String): String {
    val withoutTokens =
        text
            .replace(AUTH_HEADER_TOKEN_REGEX, REDACTED)
            .replace(JWT_REGEX, REDACTED)
    return if ('@' in withoutTokens) {
        withoutTokens.replace(EMAIL_REGEX, REDACTED)
    } else {
        withoutTokens
    }
}

private fun String.isSensitiveKey(): Boolean =
    lowercase(Locale.ROOT).filter { ch -> ch != '-' && ch != '_' } in SENSITIVE_KEYS
