/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.defaultheaders.DefaultHeaders

internal const val DEFAULT_CACHE_CONTROL = "no-store, private"

fun Application.configureDefaultHeaders() {
    val env = environment.config.propertyOrNull("ktor.environment")?.getString() ?: "local"

    install(DefaultHeaders) {
        header("Server", "")
        header("X-Powered-By", "")
        header("X-Content-Type-Options", "nosniff")
        header("X-Frame-Options", "DENY")
        header("X-XSS-Protection", "0")
        header("Referrer-Policy", "no-referrer")
        if (env == "production") {
            header("Strict-Transport-Security", "max-age=63072000; includeSubDomains; preload")
        }
        header(
            "Content-Security-Policy",
            "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
        )

        header("Cross-Origin-Opener-Policy", "same-origin")
        header("Cross-Origin-Embedder-Policy", "require-corp")
        header("Cross-Origin-Resource-Policy", "same-origin")
        header("Permissions-Policy", "camera=(), microphone=(), geolocation=(), interest-cohort=(), payment=()")

        header("Cache-Control", DEFAULT_CACHE_CONTROL)
        header("X-Permitted-Cross-Domain-Policies", "none")
        header("X-DNS-Prefetch-Control", "off")
    }
}
