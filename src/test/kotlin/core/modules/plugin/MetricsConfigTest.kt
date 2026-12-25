/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.configureTestEnvironment
import com.mozgobolt.core.installTestModules
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.metrics.PrometheusMetrics
import com.mozgobolt.core.routing.dto.response.PROBLEM_JSON_CONTENT_TYPE
import com.mozgobolt.core.routing.dto.response.ProblemDetails
import com.mozgobolt.feature.health.routing.infrastructureRoutes
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.provide
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MetricsConfigTest {
    @Test
    fun `enabled metrics expose request histograms and pool gauges without measuring scrape requests`() {
        val metrics = PrometheusMetrics(enabled = true)
        val dataSource = hikaricpDataSource()

        try {
            testApplication {
                configureTestEnvironment()
                application {
                    installTestModules(prometheusMetrics = metrics)
                    dependencies {
                        provide<AppConfig> { testConfig(metricsEnabled = true) }
                        provide<DataSource> { dataSource }
                    }
                    configureMetrics()
                    routing {
                        get("/metrics-probe/{vehicleId}") {
                            call.respondText("ok")
                        }
                    }
                }

                assertEquals(HttpStatusCode.OK, client.get("/metrics-probe/1").status)
                assertEquals(HttpStatusCode.OK, client.get("/metrics-probe/2").status)
                val response = client.get("/metrics")
                val body = response.bodyAsText()

                assertEquals(HttpStatusCode.OK, response.status)
                assertTrue(response.headers[HttpHeaders.ContentType].orEmpty().contains("version=0.0.4"))
                assertContains(body, "ktor_http_server_requests_seconds_count")
                assertContains(body, "route=\"/metrics-probe/{vehicleId}\"")
                assertContains(body, "hikaricp_connections_active")
                assertFalse(body.contains("route=\"/metrics-probe/1\""))
                assertFalse(body.contains("route=\"/metrics-probe/2\""))
                assertFalse(body.contains("route=\"/metrics\""))
            }
        } finally {
            metrics.close()
            dataSource.close()
        }
    }

    @Test
    fun `metrics endpoint is absent by default`() {
        val metrics = PrometheusMetrics(enabled = false)

        testApplication {
            configureTestEnvironment()
            application {
                installTestModules(prometheusMetrics = metrics)
                dependencies {
                    provide<AppConfig> { testConfig(metricsEnabled = false) }
                }
                configureMetrics()
            }

            assertEquals(HttpStatusCode.NotFound, client.get("/metrics").status)
        }
    }

    @Test
    fun `metrics endpoint requires matching bearer token when authToken is configured`() {
        val metrics = PrometheusMetrics(enabled = true)
        val dataSource = hikaricpDataSource()
        val expectedToken = UUID.randomUUID().toString()

        try {
            testApplication {
                configureTestEnvironment()
                application {
                    installTestModules(prometheusMetrics = metrics)
                    dependencies {
                        provide<AppConfig> { testConfig(metricsEnabled = true, authToken = expectedToken) }
                        provide<DataSource> { dataSource }
                    }
                    configureMetrics()
                }

                assertUnauthorizedMetricsResponse(client.get("/metrics"))
                assertUnauthorizedMetricsResponse(
                    client.get("/metrics") {
                        header(HttpHeaders.Authorization, "Basic ${UUID.randomUUID()}")
                    },
                )
                assertUnauthorizedMetricsResponse(
                    client.get("/metrics") {
                        header(HttpHeaders.Authorization, "Bearer ")
                    },
                )
                assertUnauthorizedMetricsResponse(
                    client.get("/metrics") {
                        header(HttpHeaders.Authorization, "Bearer ${UUID.randomUUID()} ${UUID.randomUUID()}")
                    },
                )
                assertUnauthorizedMetricsResponse(
                    client.get("/metrics") {
                        header(HttpHeaders.Authorization, "Bearer ${UUID.randomUUID()}")
                    },
                )

                val authorizedResponse =
                    client.get("/metrics") {
                        header(HttpHeaders.Authorization, "Bearer $expectedToken")
                    }
                assertEquals(HttpStatusCode.OK, authorizedResponse.status)
                assertTrue(authorizedResponse.headers[HttpHeaders.ContentType].orEmpty().contains("version=0.0.4"))
                assertContains(authorizedResponse.bodyAsText(), "hikaricp_connections_active")

                val lowercaseSchemeResponse =
                    client.get("/metrics") {
                        header(HttpHeaders.Authorization, "bearer $expectedToken")
                    }
                assertEquals(HttpStatusCode.OK, lowercaseSchemeResponse.status)
                assertContains(lowercaseSchemeResponse.bodyAsText(), "hikaricp_connections_active")
            }
        } finally {
            metrics.close()
            dataSource.close()
        }
    }

    @Test
    fun `metrics endpoint fails closed in production when authToken is blank`() {
        val metrics = PrometheusMetrics(enabled = true)
        val dataSource = hikaricpDataSource()

        try {
            testApplication {
                configureTestEnvironment(environmentName = "production")
                application {
                    installTestModules(prometheusMetrics = metrics)
                    dependencies {
                        provide<AppConfig> { testConfig(metricsEnabled = true, authToken = "") }
                        provide<DataSource> { dataSource }
                    }
                    configureMetrics()
                }

                assertUnauthorizedMetricsResponse(client.get("/metrics"))
                assertUnauthorizedMetricsResponse(
                    client.get("/metrics") {
                        header(HttpHeaders.Authorization, "Bearer ${UUID.randomUUID()}")
                    },
                )
                assertUnauthorizedMetricsResponse(
                    client.get("/metrics") {
                        header(HttpHeaders.Authorization, "Bearer ")
                    },
                )
            }
        } finally {
            metrics.close()
            dataSource.close()
        }
    }

    @Test
    fun `metrics endpoint enforces bearer token in production for valid wrong and whitespace-only tokens`() {
        val metrics = PrometheusMetrics(enabled = true)
        val dataSource = hikaricpDataSource()
        val expectedToken = UUID.randomUUID().toString()

        try {
            testApplication {
                configureTestEnvironment(environmentName = "production")
                application {
                    installTestModules(prometheusMetrics = metrics)
                    dependencies {
                        provide<AppConfig> { testConfig(metricsEnabled = true, authToken = expectedToken) }
                        provide<DataSource> { dataSource }
                    }
                    configureMetrics()
                }

                assertUnauthorizedMetricsResponse(client.get("/metrics"))
                assertUnauthorizedMetricsResponse(
                    client.get("/metrics") {
                        header(HttpHeaders.Authorization, "Bearer ${UUID.randomUUID()}")
                    },
                )

                val authorizedResponse =
                    client.get("/metrics") {
                        header(HttpHeaders.Authorization, "Bearer $expectedToken")
                    }
                assertEquals(HttpStatusCode.OK, authorizedResponse.status)
                assertContains(authorizedResponse.bodyAsText(), "hikaricp_connections_active")
            }

            testApplication {
                configureTestEnvironment(environmentName = "production")
                application {
                    installTestModules(prometheusMetrics = metrics)
                    dependencies {
                        provide<AppConfig> { testConfig(metricsEnabled = true, authToken = "   ") }
                        provide<DataSource> { dataSource }
                    }
                    configureMetrics()
                }

                assertUnauthorizedMetricsResponse(client.get("/metrics"))
                assertUnauthorizedMetricsResponse(
                    client.get("/metrics") {
                        header(HttpHeaders.Authorization, "Bearer    ")
                    },
                )
                assertUnauthorizedMetricsResponse(
                    client.get("/metrics") {
                        header(HttpHeaders.Authorization, "Bearer ${UUID.randomUUID()}")
                    },
                )
            }
        } finally {
            metrics.close()
            dataSource.close()
        }
    }

    @Test
    fun `security txt and startup paths are excluded from http request metrics`() {
        val metrics = PrometheusMetrics(enabled = true)
        val dataSource = hikaricpDataSource()

        try {
            testApplication {
                configureTestEnvironment()
                application {
                    installTestModules(prometheusMetrics = metrics)
                    dependencies {
                        provide<AppConfig> { testConfig(metricsEnabled = true) }
                        provide<DataSource> { dataSource }
                    }
                    configureMetrics()
                    routing {
                        infrastructureRoutes { true }
                    }
                }

                assertEquals(HttpStatusCode.OK, client.get("/.well-known/security.txt").status)
                assertEquals(HttpStatusCode.OK, client.get("/startup").status)
                val body = client.get("/metrics").bodyAsText()
                assertFalse(body.contains("route=\"/.well-known/security.txt\""))
                assertFalse(body.contains("route=\"/startup\""))
            }
        } finally {
            metrics.close()
            dataSource.close()
        }
    }

    private suspend fun assertUnauthorizedMetricsResponse(response: HttpResponse) {
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals("""Bearer realm="metrics"""", response.headers[HttpHeaders.WWWAuthenticate])
        assertEquals(PROBLEM_JSON_CONTENT_TYPE, response.contentType())
        val body = response.bodyAsText()
        assertEquals("UNAUTHORIZED", Json.decodeFromString<ProblemDetails>(body).code)
        assertFalse(body.contains("hikaricp_connections"))
    }

    private fun hikaricpDataSource(): HikariDataSource =
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = "jdbc:postgresql://127.0.0.1:1/metrics-test"
                username = "unused"
                password = "unused"
                minimumIdle = 0
                maximumPoolSize = 1
                initializationFailTimeout = -1
            },
        )

    private fun testConfig(
        metricsEnabled: Boolean,
        authToken: String = "",
    ) = AppConfig(
        database = AppConfig.Database(url = "unused", user = "unused", password = "unused"),
        jwt = AppConfig.Jwt(secret = "unused", issuer = "unused", audience = "unused"),
        security = AppConfig.Security(passwordPepper = "unused"),
        cors = AppConfig.Cors(),
        email = AppConfig.Email(),
        metrics = AppConfig.Metrics(enabled = metricsEnabled, authToken = authToken),
    )
}
