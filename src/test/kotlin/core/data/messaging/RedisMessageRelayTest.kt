/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.messaging

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RedisMessageRelayTest {
    @Test
    fun `createClientOptions configures reconnect, TCP keepalive, user timeout, and command timeout`() {
        val relay = RedisMessageRelay("redis://localhost:6379")
        val nativeOptions = relay.createClientOptions(isNativeTransportAvailable = true)

        assertTrue(nativeOptions.isAutoReconnect)
        assertTrue(nativeOptions.socketOptions.isTcpNoDelay)
        assertEquals(Duration.ofSeconds(5), nativeOptions.socketOptions.connectTimeout)

        val keepAlive = nativeOptions.socketOptions.keepAlive
        assertTrue(keepAlive.isEnabled)
        assertEquals(Duration.ofSeconds(30), keepAlive.idle)
        assertEquals(Duration.ofSeconds(10), keepAlive.interval)
        assertEquals(3, keepAlive.count)

        val tcpUserTimeout = nativeOptions.socketOptions.tcpUserTimeout
        assertTrue(tcpUserTimeout.isEnabled)
        assertEquals(Duration.ofSeconds(30), tcpUserTimeout.tcpUserTimeout)

        assertTrue(nativeOptions.timeoutOptions.isTimeoutCommands)

        val nioOptions = relay.createClientOptions(isNativeTransportAvailable = false)
        assertFalse(nioOptions.socketOptions.tcpUserTimeout.isEnabled)
    }
}
