/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.ratelimit

import com.mozgobolt.core.data.redis.REDIS_COMPATIBLE_SERVERS
import com.mozgobolt.core.data.redis.withRedisCompatibleServer
import com.mozgobolt.core.modules.plugin.SseLeaseAcquireResult
import com.mozgobolt.core.modules.plugin.SseLeaseRequest
import com.mozgobolt.core.skipIfNoDocker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class RedisSseConnectionLeaseStoreRealRedisTest {
    @Test
    fun `constructor rejects blank namespace or blank key secret and unstarted store fails closed`() =
        runBlocking {
            val secret = UUID.randomUUID().toString()
            assertFailsWith<IllegalStateException> {
                RedisSseConnectionLeaseStore("redis://127.0.0.1:6379", "   ", secret)
            }
            assertFailsWith<IllegalStateException> {
                RedisSseConnectionLeaseStore("redis://127.0.0.1:6379", "ns", " ")
            }

            val unstarted = RedisSseConnectionLeaseStore("redis://127.0.0.1:6379", "ns", secret)
            assertEquals(
                SseLeaseAcquireResult.StoreUnavailable,
                unstarted.tryAcquire(
                    SseLeaseRequest(
                        leaseId = "lease-1",
                        userId = 1L,
                        sourceIpKey = "198.51.100.1",
                        maxPerUser = 2,
                        maxPerIp = 5,
                        ttl = 5.seconds,
                    ),
                ),
            )
            assertFalse(unstarted.renew("lease-1", 1L, "198.51.100.1", 5.seconds))
            unstarted.release("lease-1", 1L, "198.51.100.1")
            unstarted.stop()
        }

    @Test
    fun `shared lease store enforces per-user and per-ip caps, renews, releases, expires, and hashes keys`() =
        runBlocking<Unit> {
            skipIfNoDocker()

            val server = REDIS_COMPATIBLE_SERVERS.first()
            val secret = UUID.randomUUID().toString()
            withRedisCompatibleServer(server) { container, uri ->
                val storeA = RedisSseConnectionLeaseStore(uri, "test-issuer:test-audience", secret)
                val storeB = RedisSseConnectionLeaseStore(uri, "test-issuer:test-audience", secret)
                try {
                    storeA.start()
                    storeB.start()
                    assertFailsWith<IllegalStateException> { storeA.start() }

                    val ip = "198.51.100.77"
                    val results =
                        coroutineScope {
                            (1..12)
                                .map { idx ->
                                    async(Dispatchers.IO) {
                                        val store = if (idx % 2 == 0) storeA else storeB
                                        store.tryAcquire(
                                            SseLeaseRequest(
                                                leaseId = "lease-$idx",
                                                userId = 42L,
                                                sourceIpKey = ip,
                                                maxPerUser = 2,
                                                maxPerIp = 3,
                                                ttl = 30.seconds,
                                            ),
                                        )
                                    }
                                }.awaitAll()
                        }
                    assertEquals(
                        2,
                        results.count { it == SseLeaseAcquireResult.Acquired },
                        "maxPerUser=2 must cap concurrent acquires",
                    )
                    assertEquals(
                        10,
                        results.count { it == SseLeaseAcquireResult.LimitExceeded },
                        "remaining concurrent acquires must report LimitExceeded",
                    )

                    // Different user from same IP can acquire only 1 more slot (maxPerIp=3).
                    assertEquals(
                        SseLeaseAcquireResult.Acquired,
                        storeB.tryAcquire(
                            SseLeaseRequest(
                                leaseId = "lease-u2-1",
                                userId = 99L,
                                sourceIpKey = ip,
                                maxPerUser = 2,
                                maxPerIp = 3,
                                ttl = 30.seconds,
                            ),
                        ),
                    )
                    assertEquals(
                        SseLeaseAcquireResult.LimitExceeded,
                        storeA.tryAcquire(
                            SseLeaseRequest(
                                leaseId = "lease-u2-2",
                                userId = 99L,
                                sourceIpKey = ip,
                                maxPerUser = 2,
                                maxPerIp = 3,
                                ttl = 30.seconds,
                            ),
                        ),
                        "maxPerIp=3 must block 4th lease on same IP with LimitExceeded",
                    )

                    // Renew succeeds for active lease and fails for unknown lease.
                    assertTrue(storeA.renew("lease-u2-1", 99L, ip, 30.seconds))
                    assertFalse(storeA.renew("nonexistent-lease", 99L, ip, 30.seconds))

                    // Release frees the slot immediately.
                    storeB.release("lease-u2-1", 99L, ip)
                    assertEquals(
                        SseLeaseAcquireResult.Acquired,
                        storeA.tryAcquire(
                            SseLeaseRequest(
                                leaseId = "lease-u2-3",
                                userId = 99L,
                                sourceIpKey = ip,
                                maxPerUser = 2,
                                maxPerIp = 3,
                                ttl = 150.milliseconds,
                            ),
                        ),
                    )

                    // Short TTL lease expires automatically without explicit release.
                    delay(350.milliseconds)
                    assertFalse(storeA.renew("lease-u2-3", 99L, ip, 5.seconds))
                    assertEquals(
                        SseLeaseAcquireResult.Acquired,
                        storeB.tryAcquire(
                            SseLeaseRequest(
                                leaseId = "lease-u2-4",
                                userId = 99L,
                                sourceIpKey = ip,
                                maxPerUser = 2,
                                maxPerIp = 3,
                                ttl = 5.seconds,
                            ),
                        ),
                    )

                    // Verify every Redis key is HMAC-hashed with no raw IP or userId.
                    val keys =
                        container
                            .execInContainer(server.cliCommand, "--raw", "KEYS", "mozgobolt:sse-leases:v1:*")
                            .stdout
                            .lineSequence()
                            .map(String::trim)
                            .filter(String::isNotBlank)
                            .toList()
                    val expectedKeyPattern = Regex("^mozgobolt:sse-leases:v1:[A-Za-z0-9_-]+$")
                    assertTrue(keys.isNotEmpty())
                    assertTrue(keys.all(expectedKeyPattern::matches), "Unexpected raw Redis keys: $keys")
                    assertFalse(keys.any { key -> ip in key }, "Redis keys must not contain raw source IP")

                    // Stopping the Redis backend must surface StoreUnavailable rather than LimitExceeded.
                    container.stop()
                    assertEquals(
                        SseLeaseAcquireResult.StoreUnavailable,
                        storeA.tryAcquire(
                            SseLeaseRequest(
                                leaseId = "lease-outage",
                                userId = 100L,
                                sourceIpKey = ip,
                                maxPerUser = 2,
                                maxPerIp = 3,
                                ttl = 5.seconds,
                            ),
                        ),
                    )
                } finally {
                    storeA.stop()
                    storeB.stop()
                }
            }
        }
}
