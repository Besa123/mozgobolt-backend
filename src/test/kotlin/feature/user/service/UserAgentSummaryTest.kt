/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.user.service

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UserAgentSummaryTest {
    @Test
    fun `parseUserAgentSummary normalizes browsers mobile apps and strips control chars`() {
        assertNull(parseUserAgentSummary(null))
        assertNull(parseUserAgentSummary("   \r\n\t  "))
        assertEquals(
            "Chrome on macOS",
            parseUserAgentSummary(
                "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36",
            ),
        )
        assertEquals(
            "Safari on iOS",
            parseUserAgentSummary(
                "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Safari/604.1",
            ),
        )
        assertEquals(
            "Firefox on Linux",
            parseUserAgentSummary("Mozilla/5.0 (X11; Linux x86_64; rv:131.0) Gecko/20100101 Firefox/131.0"),
        )
        assertEquals("MozgoBolt App on Android", parseUserAgentSummary("MozgoBolt/1.2.0 (Android 15)"))
        assertEquals("curl", parseUserAgentSummary("curl/8.7.1"))
        val unknown = parseUserAgentSummary("CustomScraper\u0000\u0007/99.9")
        assertEquals("Unknown Client", unknown)
        assertTrue((unknown?.length ?: 0) <= 120)
    }
}
