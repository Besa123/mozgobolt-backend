/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val SWAGGER_ASSET_URL_ROOT = "/swagger-ui-assets/5.36.0"
private const val SWAGGER_WEBJAR_RESOURCE_ROOT = "META-INF/resources/webjars/swagger-ui-dist/5.36.0"
private val SCRIPT_OPENING_TAG = Regex("<script\\b[^>]*>")

class SwaggerConfigTest {
    @Test
    fun `swagger ui, spec, assets and init return 404 in production, staging, and missing environment`() {
        listOf("production", "staging", null).forEach { env ->
            testApplication {
                if (env != null) {
                    environment {
                        config = MapApplicationConfig("ktor.environment" to env)
                    }
                }
                application { configureSwagger() }

                assertEquals(HttpStatusCode.NotFound, client.get("/swagger-ui").status)
                assertEquals(HttpStatusCode.NotFound, client.get("/openapi.json").status)
                assertEquals(HttpStatusCode.NotFound, client.get("$SWAGGER_ASSET_URL_ROOT/swagger-ui.css").status)
                assertEquals(
                    HttpStatusCode.NotFound,
                    client.get("$SWAGGER_ASSET_URL_ROOT/swagger-ui-bundle.js").status,
                )
                assertEquals(HttpStatusCode.NotFound, client.get("/swagger-ui-init.js").status)
            }
        }
    }

    @Test
    fun `local swagger html references self hosted assets and external init`() =
        testApplication {
            environment {
                config = MapApplicationConfig("ktor.environment" to "local")
            }
            application { configureSwagger() }

            val response = client.get("/swagger-ui")
            val html = response.bodyAsText()

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(ContentType.Text.Html, response.contentType()?.withoutParameters())
            assertTrue(html.contains("<title>MozgoBolt API - Swagger UI</title>"))
            assertTrue(html.contains("name=\"viewport\""))
            assertTrue(html.contains("href=\"/swagger-ui-assets/5.36.0/swagger-ui.css\""))
            assertTrue(html.contains("src=\"/swagger-ui-assets/5.36.0/swagger-ui-bundle.js\""))
            assertTrue(html.contains("src=\"/swagger-ui-assets/5.36.0/swagger-ui-standalone-preset.js\""))
            assertTrue(html.contains("src=\"/swagger-ui-init.js\""))
            assertFalse(html.contains("cdn.jsdelivr.net"))
            assertFalse(html.contains("swagger-ui-dist@3"))
            assertFalse(html.contains("SwaggerUIBundle("))
            assertFalse(html.contains("http://"))
            assertFalse(html.contains("https://"))
            assertTrue(SCRIPT_OPENING_TAG.findAll(html).all { it.value.contains("src=\"") })
        }

    @Test
    fun `local swagger css and scripts are served from the pinned webjar`() =
        testApplication {
            environment {
                config = MapApplicationConfig("ktor.environment" to "local")
            }
            application { configureSwagger() }

            val css = client.get("$SWAGGER_ASSET_URL_ROOT/swagger-ui.css")
            val cssBytes = css.bodyAsBytes()
            assertEquals(HttpStatusCode.OK, css.status)
            assertEquals(ContentType.Text.CSS, css.contentType()?.withoutParameters())
            assertTrue(cssBytes.isNotEmpty())
            assertContentEquals(classpathResource("$SWAGGER_WEBJAR_RESOURCE_ROOT/swagger-ui.css"), cssBytes)

            val bundle = client.get("$SWAGGER_ASSET_URL_ROOT/swagger-ui-bundle.js")
            val bundleBytes = bundle.bodyAsBytes()
            assertEquals(HttpStatusCode.OK, bundle.status)
            assertEquals("javascript", bundle.contentType()?.contentSubtype)
            assertTrue(bundleBytes.isNotEmpty())
            assertContentEquals(classpathResource("$SWAGGER_WEBJAR_RESOURCE_ROOT/swagger-ui-bundle.js"), bundleBytes)

            val preset = client.get("$SWAGGER_ASSET_URL_ROOT/swagger-ui-standalone-preset.js")
            val presetBytes = preset.bodyAsBytes()
            assertEquals(HttpStatusCode.OK, preset.status)
            assertEquals("javascript", preset.contentType()?.contentSubtype)
            assertTrue(presetBytes.isNotEmpty())
            assertContentEquals(
                classpathResource("$SWAGGER_WEBJAR_RESOURCE_ROOT/swagger-ui-standalone-preset.js"),
                presetBytes,
            )
        }

    @Test
    fun `local swagger init script is served from the classpath and configures the standalone ui`() =
        testApplication {
            environment {
                config = MapApplicationConfig("ktor.environment" to "local")
            }
            application { configureSwagger() }

            val response = client.get("/swagger-ui-init.js")
            val initScript = response.bodyAsText()

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(ContentType.Application.JavaScript, response.contentType()?.withoutParameters())
            assertTrue(initScript.isNotEmpty())
            assertContentEquals(classpathResource("swagger-ui-init.js"), initScript.encodeToByteArray())
            assertTrue(initScript.contains("url: \"/openapi.json\""))
            assertTrue(initScript.contains("dom_id: \"#swagger-ui\""))
            assertTrue(initScript.contains("SwaggerUIBundle.presets.apis"))
            assertTrue(initScript.contains("SwaggerUIStandalonePreset"))
            assertTrue(initScript.contains("layout: \"StandaloneLayout\""))
            assertFalse(initScript.contains("http://"))
            assertFalse(initScript.contains("https://"))
        }

    @Test
    fun `swagger html csp allows same origin scripts styles and connect while default csp stays strict`() =
        testApplication {
            environment {
                config = MapApplicationConfig("ktor.environment" to "local")
            }
            application {
                configureDefaultHeaders()
                configureSwagger()
                routing {
                    get("/strict-csp") {
                        call.respond(HttpStatusCode.OK)
                    }
                }
            }

            val swaggerResponse = client.get("/swagger-ui")
            val strictResponse = client.get("/strict-csp")
            val swaggerCsp = cspDirectives(swaggerResponse.headers["Content-Security-Policy"])

            assertEquals(HttpStatusCode.OK, swaggerResponse.status)
            assertEquals(HttpStatusCode.OK, strictResponse.status)
            assertEquals(1, swaggerResponse.headers.getAll("Content-Security-Policy")?.size)
            assertEquals("'none'", swaggerCsp["default-src"])
            assertEquals("'self'", swaggerCsp["script-src"])
            assertEquals("'self' 'unsafe-inline'", swaggerCsp["style-src"])
            assertEquals("'self' data:", swaggerCsp["img-src"])
            assertEquals("'self'", swaggerCsp["connect-src"])
            assertEquals("'none'", swaggerCsp["frame-ancestors"])
            assertEquals("'none'", swaggerCsp["base-uri"])
            assertEquals("'none'", swaggerCsp["form-action"])
            assertEquals(
                "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
                strictResponse.headers["Content-Security-Policy"],
            )
        }
}

private fun cspDirectives(header: String?): Map<String, String> =
    header
        .orEmpty()
        .split(';')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .associate { it.substringBefore(' ') to it.substringAfter(' ', missingDelimiterValue = "") }

private fun classpathResource(path: String): ByteArray {
    val classLoader = SwaggerConfigTest::class.java.classLoader
    val bytes = classLoader.getResourceAsStream(path)?.use { it.readBytes() }
    assertNotNull(bytes, "Missing classpath resource: $path")
    assertTrue(bytes.isNotEmpty(), "Empty classpath resource: $path")
    return bytes
}
