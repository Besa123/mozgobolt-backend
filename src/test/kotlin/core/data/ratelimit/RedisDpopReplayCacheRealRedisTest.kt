/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.ratelimit

import com.mozgobolt.core.data.redis.REDIS_COMPATIBLE_SERVERS
import com.mozgobolt.core.data.redis.withRedisCompatibleServer
import com.mozgobolt.core.domain.security.DpopReplayResult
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class RedisDpopReplayCacheRealRedisTest {
    @Test
    fun `RedisDpopReplayCache accepts fresh jti, rejects replay, isolates by jkt, expires, and fails closed`() =
        runBlocking<Unit> {
            skipIfNoDocker()

            val server = REDIS_COMPATIBLE_SERVERS.first()
            val secret = UUID.randomUUID().toString()
            withRedisCompatibleServer(server) { _, uri ->
                val cache =
                    RedisDpopReplayCache(
                        redisUri = uri,
                        namespace = "dpop-test-${UUID.randomUUID()}",
                        keySecret = secret,
                    )
                cache.start()
                try {
                    val jktA = "jkt-${UUID.randomUUID()}"
                    val jktB = "jkt-${UUID.randomUUID()}"
                    val jti = "jti-${UUID.randomUUID()}"

                    assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jktA, jti, 5.seconds))
                    assertEquals(DpopReplayResult.Replayed, cache.markIfFresh(jktA, jti, 5.seconds))
                    assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jktB, jti, 5.seconds))

                    val concurrentJti = "jti-race-${UUID.randomUUID()}"
                    val raceOutcomes =
                        coroutineScope {
                            (1..16)
                                .map {
                                    async(Dispatchers.Default) {
                                        cache.markIfFresh(jktA, concurrentJti, 5.seconds)
                                    }
                                }.awaitAll()
                        }
                    assertEquals(1, raceOutcomes.count { it == DpopReplayResult.Accepted })
                    assertEquals(15, raceOutcomes.count { it == DpopReplayResult.Replayed })

                    val shortLivedJti = "jti-ttl-${UUID.randomUUID()}"
                    assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jktA, shortLivedJti, 150.milliseconds))
                    delay(250.milliseconds)
                    assertEquals(DpopReplayResult.Accepted, cache.markIfFresh(jktA, shortLivedJti, 5.seconds))
                } finally {
                    cache.stop()
                }

                assertEquals(
                    DpopReplayResult.StoreUnavailable,
                    cache.markIfFresh("jkt-after-stop", "jti-after-stop", 5.seconds),
                )
            }
        }
}
