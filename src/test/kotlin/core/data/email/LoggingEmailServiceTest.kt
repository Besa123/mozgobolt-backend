/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.email

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LoggingEmailServiceTest {
    @Test
    fun `default logger path sends the message type without exposing sensitive data`() {
        val logbackLogger =
            checkNotNull(LoggerFactory.getLogger("com.mozgobolt.core.data.email.LoggingEmailService")) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logbackLogger.addAppender(appender)
        val recipient = "private-${UUID.randomUUID()}@example.invalid"
        val token = UUID.randomUUID().toString()
        try {
            runBlocking {
                LoggingEmailService().sendVerificationEmail(
                    to = recipient,
                    token = token,
                )
            }
            val rendered = appender.list.joinToString("\n") { it.formattedMessage }
            assertEquals(1, appender.list.size)
            assertTrue(rendered.contains("type=verification"))
            assertFalse(rendered.contains(recipient))
            assertFalse(rendered.contains(token))
        } finally {
            logbackLogger.detachAppender(appender)
            appender.stop()
        }
    }

    @Test
    fun `development fallback never logs recipient addresses or raw tokens`() {
        runBlocking {
            val logMessages = mutableListOf<String>()
            val service = LoggingEmailService(logMessages::add)
            val recipient = "private-${UUID.randomUUID()}@example.invalid"
            val verificationToken = UUID.randomUUID().toString()
            val resetToken = UUID.randomUUID().toString()

            service.sendVerificationEmail(recipient, verificationToken)
            service.sendPasswordResetEmail(recipient, resetToken)

            val logs = logMessages.joinToString("\n")
            assertEquals(2, logMessages.size)
            assertFalse(logs.contains(recipient))
            assertFalse(logs.contains(verificationToken))
            assertFalse(logs.contains(resetToken))
        }
    }
}
