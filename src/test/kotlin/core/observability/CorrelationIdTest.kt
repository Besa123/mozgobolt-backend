/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.observability

import io.ktor.callid.withCallId
import kotlinx.coroutines.runBlocking
import org.slf4j.MDC
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CorrelationIdTest {
    @Test
    fun `accepts a valid id and rejects invalid ids`() {
        assertEquals("abc-123", CorrelationId("abc-123").value)
        assertFailsWith<IllegalArgumentException> { CorrelationId("") }
        assertFailsWith<IllegalArgumentException> { CorrelationId(" ") }
        assertFailsWith<IllegalArgumentException> { CorrelationId("a".repeat(37)) }
        assertFailsWith<IllegalArgumentException> { CorrelationId("bad\nid") }
    }

    @Test
    fun `parseOrNull degrades invalid values to null without throwing`() {
        assertEquals("abc-123", CorrelationId.parseOrNull("abc-123")?.value)
        assertNull(CorrelationId.parseOrNull(null))
        assertNull(CorrelationId.parseOrNull(""))
        assertNull(CorrelationId.parseOrNull("   "))
        assertNull(CorrelationId.parseOrNull("a".repeat(37)))
        assertNull(CorrelationId.parseOrNull("bad\nid"))
    }

    @Test
    fun `currentCorrelationId reads the Ktor call id and defaults to null`() =
        runBlocking {
            assertNull(currentCorrelationId())
            withCallId("550e8400-e29b-41d4-a716-446655440000") {
                assertEquals(
                    "550e8400-e29b-41d4-a716-446655440000",
                    currentCorrelationId()?.value,
                )
            }
            withCallId("bad\nid") {
                assertNull(currentCorrelationId())
            }
            assertNull(currentCorrelationId())
        }

    @Test
    fun `withCorrelationIdMdc mirrors and restores MDC`() =
        runBlocking {
            MDC.remove(CorrelationId.MDC_KEY)
            withCorrelationIdMdc(CorrelationId("req-1")) {
                assertEquals("req-1", MDC.get(CorrelationId.MDC_KEY))
            }
            assertNull(MDC.get(CorrelationId.MDC_KEY))
        }
}
