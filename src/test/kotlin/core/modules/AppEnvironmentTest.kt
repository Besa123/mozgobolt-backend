/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules

import io.ktor.server.config.MapApplicationConfig
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppEnvironmentTest {
    @Test
    fun `AppEnvironment from classifies known environments case-insensitively and fails closed on unknown`() {
        listOf("local", "LOCAL", " dev ", "development").forEach { raw ->
            val env = AppEnvironment.from(raw)
            assertEquals(AppEnvironment.LOCAL, env)
            assertTrue(env.isLocalOrTest)
            assertFalse(env.isProductionHardened)
        }

        listOf("test", " TEST ").forEach { raw ->
            val env = AppEnvironment.from(raw)
            assertEquals(AppEnvironment.TEST, env)
            assertTrue(env.isLocalOrTest)
            assertFalse(env.isProductionHardened)
        }

        listOf("staging", " STAGING ").forEach { raw ->
            val env = AppEnvironment.from(raw)
            assertEquals(AppEnvironment.STAGING, env)
            assertFalse(env.isLocalOrTest)
            assertTrue(env.isProductionHardened)
        }

        listOf("production", "PROD", " prod ").forEach { raw ->
            val env = AppEnvironment.from(raw)
            assertEquals(AppEnvironment.PRODUCTION, env)
            assertFalse(env.isLocalOrTest)
            assertTrue(env.isProductionHardened)
        }

        listOf(null, "", "   ", "prodction", "qa", "sandbox").forEach { raw ->
            val env = AppEnvironment.from(raw)
            assertEquals(AppEnvironment.UNKNOWN, env)
            assertFalse(env.isLocalOrTest)
            assertTrue(env.isProductionHardened)
        }
    }

    @Test
    fun `Application appEnvironment fails closed to UNKNOWN when ktor environment is absent`() =
        testApplication {
            application {
                assertEquals(AppEnvironment.UNKNOWN, appEnvironment())
                assertTrue(appEnvironment().isProductionHardened)
            }
        }

    @Test
    fun `Application appEnvironment parses configured ktor environment`() =
        testApplication {
            environment {
                config = MapApplicationConfig("ktor.environment" to "staging")
            }
            application {
                assertEquals(AppEnvironment.STAGING, appEnvironment())
                assertTrue(appEnvironment().isProductionHardened)
            }
        }
}
