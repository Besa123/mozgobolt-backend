/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

import com.mozgobolt.core.observability.AuditRequestContext
import com.mozgobolt.core.observability.AuditRequestContextElement
import com.mozgobolt.core.observability.AuditSourceIpHasher
import com.mozgobolt.core.observability.sanitizeAuditToken
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.plugins.callid.callId
import io.ktor.util.pipeline.PipelinePhase
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.util.Base64

private const val EPHEMERAL_KEY_BYTE_LENGTH = 32
private const val PRODUCTION_ENVIRONMENT = "production"
private val logger = KotlinLogging.logger {}
private val AUDIT_REQUEST_CONTEXT_PHASE = PipelinePhase("AuditRequestContext")

private val EPHEMERAL_FALLBACK_KEY: String by lazy {
    val bytes = ByteArray(EPHEMERAL_KEY_BYTE_LENGTH)
    SecureRandom().nextBytes(bytes)
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/**
 * Installs an HTTP pipeline phase that captures request forensics metadata ([AuditRequestContext])
 * for security audit logging.
 *
 * Ordering invariant: `configureForwardedHeaders()` runs in [ApplicationCallPipeline.Setup] and
 * `configureCallId()` runs in [ApplicationCallPipeline.Monitoring]. Registering
 * [AUDIT_REQUEST_CONTEXT_PHASE] immediately after [ApplicationCallPipeline.Monitoring] ensures both
 * `call.callId` and `call.sourceIpRateLimitKey()` are resolved before `Plugins` or `Call` handlers
 * run, while keeping the coroutine context active across `tx.transactional` dispatcher hops.
 */
fun Application.configureAuditRequestContext() {
    val env = environment.config.propertyOrNull("ktor.environment")?.getString() ?: "local"
    val configuredKey =
        environment.config
            .propertyOrNull("app.security.auditIpHmacKey")
            ?.run { getString().takeIf(String::isNotBlank) }
    val hmacKey =
        when {
            configuredKey != null -> {
                configuredKey
            }

            env == PRODUCTION_ENVIRONMENT -> {
                error("AUDIT_IP_HMAC_KEY must be configured in production")
            }

            else -> {
                logger.warn {
                    "AUDIT_IP_HMAC_KEY is not set; using a process-ephemeral fallback key for audit sourceIpHash"
                }
                EPHEMERAL_FALLBACK_KEY
            }
        }
    val ipHasher = AuditSourceIpHasher(hmacKey)

    insertPhaseAfter(ApplicationCallPipeline.Monitoring, AUDIT_REQUEST_CONTEXT_PHASE)
    intercept(AUDIT_REQUEST_CONTEXT_PHASE) {
        val auditContext =
            AuditRequestContext(
                requestId = sanitizeAuditToken(call.callId),
                sourceIpHash = ipHasher.hash(call.sourceIpRateLimitKey()),
            )
        withContext(AuditRequestContextElement(auditContext)) {
            proceed()
        }
    }
}
