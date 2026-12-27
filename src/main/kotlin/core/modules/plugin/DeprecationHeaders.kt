/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.utility.functions.runSyncCatching
import io.ktor.http.HttpHeaders
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import java.net.URI
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val DEPRECATION_HEADER = "Deprecation"
internal const val SUNSET_HEADER = "Sunset"
private const val HTTPS_SCHEME = "https"

// RFC 8594 §3 / RFC 9110 §5.6.7 IMF-fixdate requires a 2-digit day-of-month ("01".."31").
private val IMF_FIXDATE_UTC_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)

/**
 * Wraps child routes with RFC 9745 `Deprecation` (`@<epochSeconds>`), optional RFC 8594 `Sunset`
 * (IMF-fixdate in GMT), and optional RFC 8288 `Link` (`<uri>; rel="sunset"`) response headers.
 *
 * Designed to nest inside role-authorization wrappers (e.g. `protectedApi { anyAuthenticatedRole { ... } }`).
 */
fun Route.deprecatedEndpoint(
    deprecatedAt: Instant,
    sunsetAt: Instant? = null,
    link: String? = null,
    build: Route.() -> Unit,
): Route {
    require(sunsetAt == null || !sunsetAt.isBefore(deprecatedAt)) {
        "sunsetAt (${sunsetAt ?: "<none>"}) must not be before deprecatedAt ($deprecatedAt)"
    }
    if (link != null) {
        require(isValidDeprecationLink(link)) {
            "link must be a valid relative path or https:// URI without control characters or angle brackets"
        }
    }

    val deprecationValue = "@${deprecatedAt.epochSecond}"
    val sunsetValue = sunsetAt?.let(IMF_FIXDATE_UTC_FORMATTER::format)
    val linkRel = if (sunsetAt != null) "sunset" else "deprecation"
    val linkValue = link?.let { "<$it>; rel=\"$linkRel\"" }

    val child = createChild(DeprecatedEndpointRouteSelector())
    child.install(DeprecationHeadersPlugin) {
        this.deprecationHeaderValue = deprecationValue
        this.sunsetHeaderValue = sunsetValue
        this.linkHeaderValue = linkValue
    }
    child.build()
    return child
}

@Suppress("Ssrf") // Pure syntax validation of a static route-registration Link header; no network I/O.
private fun isValidDeprecationLink(link: String): Boolean {
    if (link.isEmpty() || link.any(::isDisallowedLinkChar)) return false
    val uri = runSyncCatching { URI(link) }.getOrNull() ?: return false
    return if (link.startsWith('/')) {
        isSafeRelativeLink(link, uri)
    } else {
        isSafeHttpsLink(uri)
    }
}

private fun isDisallowedLinkChar(ch: Char): Boolean = ch.isISOControl() || ch.isWhitespace() || ch in "<>"

private fun isSafeRelativeLink(
    link: String,
    uri: URI,
): Boolean {
    val hasUnsafePrefixOrSlash = link.startsWith("//") || '\\' in link
    return !hasUnsafePrefixOrSlash && uri.scheme == null && uri.authority == null
}

private fun isSafeHttpsLink(uri: URI): Boolean =
    uri.scheme.equals(HTTPS_SCHEME, ignoreCase = true) && !uri.host.isNullOrBlank() && uri.rawUserInfo == null

private class DeprecationHeadersConfig {
    var deprecationHeaderValue: String = ""
    var sunsetHeaderValue: String? = null
    var linkHeaderValue: String? = null
}

private val DeprecationHeadersPlugin =
    createRouteScopedPlugin(
        name = "DeprecationHeaders",
        createConfiguration = ::DeprecationHeadersConfig,
    ) {
        val deprecationHeaderValue = pluginConfig.deprecationHeaderValue
        val sunsetHeaderValue = pluginConfig.sunsetHeaderValue
        val linkHeaderValue = pluginConfig.linkHeaderValue
        onCall { call ->
            val headers = call.response.headers
            if (!headers.contains(DEPRECATION_HEADER)) {
                headers.append(DEPRECATION_HEADER, deprecationHeaderValue)
            }
            if (sunsetHeaderValue != null && !headers.contains(SUNSET_HEADER)) {
                headers.append(SUNSET_HEADER, sunsetHeaderValue)
            }
            if (linkHeaderValue != null) {
                headers.append(HttpHeaders.Link, linkHeaderValue)
            }
        }
    }

// Non-data class: identity equality ensures sibling deprecated blocks get distinct child route nodes.
private class DeprecatedEndpointRouteSelector : RouteSelector() {
    override suspend fun evaluate(
        context: RoutingResolveContext,
        segmentIndex: Int,
    ): RouteSelectorEvaluation = RouteSelectorEvaluation.Transparent

    override fun toString(): String = "(deprecated)"
}
