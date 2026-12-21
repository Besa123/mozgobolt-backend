/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.audit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SecurityAuditLogTest {
    @Test
    fun `sanitizeToken strips control characters trims whitespace and bounds length`() {
        assertNull(ExposedSecurityAuditLog.sanitizeToken(null, 32))
        assertNull(ExposedSecurityAuditLog.sanitizeToken("   \n\t\r  ", 32))
        assertEquals(
            "req-123",
            ExposedSecurityAuditLog.sanitizeToken("  req-\u00001\n2\r3  ", 32),
        )
        assertEquals(
            "abcdef",
            ExposedSecurityAuditLog.sanitizeToken("abcdefghij", 6),
        )
    }
}
