/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class RuntimeCapacityConfigTest {
    @Test
    fun `CPU-bound work never defaults to every core so request handling keeps some`() {
        val cores = Runtime.getRuntime().availableProcessors()
        val config = RuntimeCapacityConfig()

        listOf(config.passwordHashConcurrency, config.imageProcessingConcurrency).forEach { concurrency ->
            assertTrue(concurrency >= 1, "at least one operation must be able to run")
            if (cores >
                1
            ) {
                assertTrue(
                    concurrency < cores,
                    "$concurrency of $cores cores leaves nothing for the rest of Dispatchers.Default",
                )
            }
        }
    }

    @Test
    fun `capacity configuration enforces lower and upper bounds`() {
        RuntimeCapacityConfig(
            databasePoolSize = RuntimeCapacityConfig.MAX_DATABASE_POOL_SIZE,
            passwordHashConcurrency = RuntimeCapacityConfig.MAX_PASSWORD_HASH_CONCURRENCY,
            imageProcessingConcurrency = RuntimeCapacityConfig.MAX_IMAGE_PROCESSING_CONCURRENCY,
        )

        assertFailsWith<IllegalArgumentException> {
            RuntimeCapacityConfig(databasePoolSize = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            RuntimeCapacityConfig(databasePoolSize = RuntimeCapacityConfig.MAX_DATABASE_POOL_SIZE + 1)
        }
        assertFailsWith<IllegalArgumentException> {
            RuntimeCapacityConfig(passwordHashConcurrency = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            RuntimeCapacityConfig(passwordHashConcurrency = RuntimeCapacityConfig.MAX_PASSWORD_HASH_CONCURRENCY + 1)
        }
        assertFailsWith<IllegalArgumentException> {
            RuntimeCapacityConfig(imageProcessingConcurrency = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            RuntimeCapacityConfig(
                imageProcessingConcurrency = RuntimeCapacityConfig.MAX_IMAGE_PROCESSING_CONCURRENCY + 1,
            )
        }
    }

    @Test
    fun `createDispatchers allocates distinct dedicated outbound SDK dispatchers`() {
        val dispatchers = RuntimeCapacityConfig().createDispatchers()
        val outboundDispatchers =
            listOf(
                dispatchers.clamAv,
                dispatchers.s3,
                dispatchers.push,
                dispatchers.pubNub,
                dispatchers.email,
                dispatchers.passwordBreach,
            )

        outboundDispatchers.forEach { outbound ->
            assertNotSame(dispatchers.database, outbound)
        }
        for (i in outboundDispatchers.indices) {
            for (j in i + 1 until outboundDispatchers.size) {
                assertNotSame(outboundDispatchers[i], outboundDispatchers[j])
            }
        }
    }
}
