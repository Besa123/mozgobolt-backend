/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.email

import com.mozgobolt.core.domain.email.EmailService
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.resend.Resend
import com.resend.core.exception.ResendException
import com.resend.core.net.RequestOptions
import com.resend.services.emails.model.CreateEmailOptions
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat

private val logger = KotlinLogging.logger {}

private val RESEND_CONNECT_TIMEOUT = Duration.ofSeconds(2)
private val RESEND_CALL_TIMEOUT = Duration.ofSeconds(4)
private const val ANTI_PHISHING_NOTICE = "MozgoBolt will never ask for your password by email."
private val HTML_ESCAPE_MAP =
    mapOf(
        '&' to "&amp;",
        '<' to "&lt;",
        '>' to "&gt;",
        '"' to "&quot;",
        '\'' to "&#39;",
    )

class ResendEmailService internal constructor(
    private val config: AppConfig,
    private val emailSender: EmailSender,
) : EmailService {
    constructor(
        config: AppConfig,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(config, ResendEmailSender(config.email.resendApiKey, ioDispatcher))

    override suspend fun sendVerificationEmail(
        to: String,
        token: String,
    ) {
        val verificationUrl = "${config.baseUrl.trimEnd('/')}/verify-email#token=$token"
        sendEmail(
            to = to,
            content = buildVerificationEmail(verificationUrl),
            logLabel = "Verification email",
            idempotencyKey = emailIdempotencyKey("verify-email", to, token),
        )
    }

    override suspend fun sendPasswordResetEmail(
        to: String,
        token: String,
    ) {
        val resetUrl = "${config.baseUrl.trimEnd('/')}/reset#token=$token"
        sendEmail(
            to = to,
            content = buildPasswordResetEmail(resetUrl),
            logLabel = "Password reset email",
            idempotencyKey = emailIdempotencyKey("reset-password", to, token),
        )
    }

    private suspend fun sendEmail(
        to: String,
        content: EmailContent,
        logLabel: String,
        idempotencyKey: String,
    ) {
        val email =
            OutgoingEmail(
                idempotencyKey = idempotencyKey,
                fromAddress = config.email.fromAddress,
                recipient = to,
                subject = content.subject,
                html = content.html,
                text = content.text,
            )

        val messageId = emailSender.send(email)

        logger.info { "$logLabel sent [id=$messageId]" }
    }

    private fun buildVerificationEmail(url: String): EmailContent {
        val escapedUrl = escapeHtml(url)
        val hours = config.email.verificationTokenExpirationHours
        return EmailContent(
            subject = "Verify your email address",
            html = buildVerificationHtml(escapedUrl, hours),
            text = buildVerificationText(url, hours),
        )
    }

    private fun buildPasswordResetEmail(url: String): EmailContent {
        val escapedUrl = escapeHtml(url)
        val minutes = config.email.resetTokenExpirationMinutes
        return EmailContent(
            subject = "Reset your password",
            html = buildPasswordResetHtml(escapedUrl, minutes),
            text = buildPasswordResetText(url, minutes),
        )
    }

    @Suppress("MultilineRawStringIndentation")
    private fun buildVerificationHtml(
        escapedUrl: String,
        expirationHours: Long,
    ): String =
        """
        <h2>Verify your MozgoBolt email address</h2>
        <p>Open the link below to verify your email address for MozgoBolt:</p>
        <p><a href="$escapedUrl">Verify Email</a></p>
        <p>Or copy and paste this full URL into your browser:<br>$escapedUrl</p>
        <p>This link expires in $expirationHours hours.</p>
        <p>$ANTI_PHISHING_NOTICE</p>
        <p>If you didn't create a MozgoBolt account, you can safely ignore this email.</p>
        """.trimIndent()

    @Suppress("MultilineRawStringIndentation")
    private fun buildVerificationText(
        url: String,
        expirationHours: Long,
    ): String =
        """
        Verify your MozgoBolt email address

        Open this link in your browser to verify your email address for MozgoBolt:
        $url

        This link expires in $expirationHours hours.
        $ANTI_PHISHING_NOTICE
        If you didn't create a MozgoBolt account, you can safely ignore this email.
        """.trimIndent()

    @Suppress("MultilineRawStringIndentation")
    private fun buildPasswordResetHtml(
        escapedUrl: String,
        expirationMinutes: Long,
    ): String =
        """
        <h2>Reset your MozgoBolt password</h2>
        <p>Open the link below to reset your MozgoBolt password:</p>
        <p><a href="$escapedUrl">Reset Password</a></p>
        <p>Or copy and paste this full URL into your browser:<br>$escapedUrl</p>
        <p>This link expires in $expirationMinutes minutes.</p>
        <p>$ANTI_PHISHING_NOTICE</p>
        <p>If you didn't request a password reset, you can safely ignore this email.</p>
        """.trimIndent()

    @Suppress("MultilineRawStringIndentation")
    private fun buildPasswordResetText(
        url: String,
        expirationMinutes: Long,
    ): String =
        """
        Reset your MozgoBolt password

        Open this link in your browser to reset your MozgoBolt password:
        $url

        This link expires in $expirationMinutes minutes.
        $ANTI_PHISHING_NOTICE
        If you didn't request a password reset, you can safely ignore this email.
        """.trimIndent()
}

private data class EmailContent(
    val subject: String,
    val html: String,
    val text: String,
)

internal data class OutgoingEmail(
    val idempotencyKey: String,
    val fromAddress: String,
    val recipient: String,
    val subject: String,
    val html: String,
    val text: String,
)

internal fun interface EmailSender {
    suspend fun send(email: OutgoingEmail): String
}

private class ResendEmailSender(
    apiKey: String,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : EmailSender {
    private val resend =
        Resend
            .builder()
            .apiKey(apiKey)
            .connectTimeout(RESEND_CONNECT_TIMEOUT)
            .readTimeout(RESEND_CALL_TIMEOUT)
            .writeTimeout(RESEND_CALL_TIMEOUT)
            .callTimeout(RESEND_CALL_TIMEOUT)
            .build()

    override suspend fun send(email: OutgoingEmail): String =
        runSuspendCatching(
            mapException = { failure -> failure.toEmailDeliveryExceptionOrNull() ?: failure },
        ) {
            runInterruptible(ioDispatcher) {
                val params =
                    CreateEmailOptions
                        .builder()
                        .from(email.fromAddress)
                        .to(email.recipient)
                        .subject(email.subject)
                        .html(email.html)
                        .text(email.text)
                        .build()

                val requestOptions =
                    RequestOptions
                        .builder()
                        .setIdempotencyKey(email.idempotencyKey)
                        .timeout(RESEND_CALL_TIMEOUT)
                        .build()
                resend.emails().send(params, requestOptions).id
            }
        }.getOrThrow { it }
}

private fun escapeHtml(value: String): String =
    buildString(value.length) {
        for (ch in value) {
            append(HTML_ESCAPE_MAP[ch] ?: ch)
        }
    }

private fun emailIdempotencyKey(
    emailKind: String,
    recipient: String,
    token: String,
): String {
    // Resend's idempotency header must not contain the verification/reset bearer token itself.
    val digest = MessageDigest.getInstance("SHA-256")
    val hash = digest.digest("$emailKind\u0000$recipient\u0000$token".toByteArray(StandardCharsets.UTF_8))
    return "mozgobolt-${HexFormat.of().formatHex(hash)}"
}

private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVER_ERROR_THRESHOLD = 500

private fun Throwable.toEmailDeliveryExceptionOrNull(): EmailDeliveryException? =
    when (this) {
        is ResendException, is IOException, is IllegalArgumentException -> toEmailDeliveryException()
        else -> null
    }

internal fun Throwable.toEmailDeliveryException(): EmailDeliveryException {
    val statusCode = (this as? ResendException)?.statusCode

    return when {
        hasIOExceptionCause() -> {
            TransientEmailDeliveryException("Network failure sending email", this)
        }

        statusCode == HTTP_TOO_MANY_REQUESTS || (statusCode != null && statusCode >= HTTP_SERVER_ERROR_THRESHOLD) -> {
            TransientEmailDeliveryException("Resend API returned $statusCode", this)
        }

        statusCode != null -> {
            PermanentEmailDeliveryException("Resend API returned $statusCode", this)
        }

        this is ResendException -> {
            TransientEmailDeliveryException("Failed to send email through Resend", this)
        }

        else -> {
            PermanentEmailDeliveryException("Unexpected email delivery failure", this)
        }
    }
}

private fun Throwable.hasIOExceptionCause(): Boolean =
    generateSequence(this) { current -> current.cause }
        .any { cause -> cause is IOException }

sealed class EmailDeliveryException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

class TransientEmailDeliveryException(
    message: String,
    cause: Throwable? = null,
) : EmailDeliveryException(message, cause)

class PermanentEmailDeliveryException(
    message: String,
    cause: Throwable? = null,
) : EmailDeliveryException(message, cause)
