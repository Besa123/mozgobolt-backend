/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import io.ktor.http.ContentType
import io.ktor.server.application.Application
import io.ktor.server.http.content.staticResources
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing

private const val SWAGGER_UI_PATH = "/swagger-ui"
private const val SWAGGER_UI_INIT_PATH = "/swagger-ui-init.js"
private const val SWAGGER_UI_ASSETS_PATH = "/swagger-ui-assets"

private const val SWAGGER_UI_WEBJAR_PACKAGE = "META-INF/resources/webjars/swagger-ui-dist"
private const val SWAGGER_UI_INIT_RESOURCE = "swagger-ui-init.js"
private const val SWAGGER_UI_CSP =
    "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; " +
        "img-src 'self' data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; " +
        "form-action 'none'"

/**
 * Serves Swagger UI at `/swagger-ui` and the OpenAPI spec at `/openapi.json`.
 *
 * The spec (`resources/openapi/documentation.json`) is hand-maintained, not generated —
 * edit it alongside route changes so it stays reviewable in PRs.
 *
 * Swagger UI is self-hosted from the pinned `swagger-ui-dist` WebJar at
 * `/swagger-ui-assets/5.36.0/...` (the WebJar directory is the static base package; the version
 * segment is part of the requested asset path), and its initializer is served from
 * `/swagger-ui-init.js`. Swagger UI 5 injects inline style attributes (for example markdown table
 * alignment) and its stylesheet embeds icons as `data:` SVGs, so only the Swagger HTML response
 * relaxes style and image sources; scripts remain `'self'` with no inline init or CDN. Production
 * never registers these routes.
 */
fun Application.configureSwagger() {
    val env = environment.config.propertyOrNull("ktor.environment")?.getString() ?: "local"
    if (env == "production") return

    val classLoader = environment.classLoader

    routing {
        get("/openapi.json") {
            val specStream = classLoader.getResourceAsStream("openapi/documentation.json")
            val spec = specStream?.run { bufferedReader().use { it.readText() } } ?: "{}"
            call.respondText(spec, ContentType.Application.Json)
        }

        get(SWAGGER_UI_PATH) {
            val htmlStream = classLoader.getResourceAsStream("swagger-ui.html")
            val html = htmlStream?.run { bufferedReader().use { it.readText() } }.orEmpty()
            call.response.header("Content-Security-Policy", SWAGGER_UI_CSP)
            call.respondText(html, ContentType.Text.Html)
        }

        get(SWAGGER_UI_INIT_PATH) {
            val initStream = classLoader.getResourceAsStream(SWAGGER_UI_INIT_RESOURCE)
            val initScript = initStream?.run { bufferedReader().use { it.readText() } }.orEmpty()
            call.respondText(initScript, ContentType.Application.JavaScript)
        }

        staticResources(
            remotePath = SWAGGER_UI_ASSETS_PATH,
            basePackage = SWAGGER_UI_WEBJAR_PACKAGE,
            index = null,
        )
    }
}
