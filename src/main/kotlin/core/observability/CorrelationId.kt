/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.observability

import io.ktor.callid.KtorCallIdContextElement
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.withContext
import org.slf4j.MDC
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Bounded, log-safe identifier that links one API request to the asynchronous outbox work it
 * enqueues. Populated from Ktor's `X-Request-Id` ([KtorCallIdContextElement]), persisted in outbox
 * rows, and restored into the worker's MDC so request and worker logs share one correlation key.
 */
@JvmInline
value class CorrelationId(
    /** The validated, non-blank correlation identifier. */
    val value: String,
) {
    init {
        require(value.isNotBlank()) { "Correlation ID must not be blank" }
        require(value.length <= MAX_LENGTH) { "Correlation ID exceeds $MAX_LENGTH characters" }
        require(value.none { it.isISOControl() }) { "Correlation ID must not contain control characters" }
    }

    /** Length and MDC-key constants for [CorrelationId]. */
    companion object {
        /** Maximum identifier length; matches the outbox `correlation_id` column width. */
        const val MAX_LENGTH = 36

        /** SLF4J MDC key under which the correlation ID is exposed in logs. */
        const val MDC_KEY = "requestId"

        /**
         * Returns a validated [CorrelationId], or `null` when [raw] is null, blank, longer than
         * [MAX_LENGTH], or contains control characters. Safe to call on untrusted or legacy input.
         */
        fun parseOrNull(raw: String?): CorrelationId? {
            if (raw.isNullOrBlank()) return null
            if (raw.length > MAX_LENGTH) return null
            if (raw.any { it.isISOControl() }) return null
            return CorrelationId(raw)
        }
    }
}

/**
 * Returns the current request's correlation ID, or `null` outside a request or when the call ID
 * is not a valid [CorrelationId] (so observability never aborts a business write).
 * Suppresses [RedundantSuspendModifier]: `coroutineContext` is a suspend property access that detekt
 * does not resolve as a suspension point.
 */
@Suppress("RedundantSuspendModifier")
suspend fun currentCorrelationId(): CorrelationId? =
    coroutineContext[KtorCallIdContextElement]?.let { element -> CorrelationId.parseOrNull(element.callId) }

/** Runs [block] with [correlationId] mirrored into SLF4J MDC so it survives dispatcher switches. */
suspend fun <T> withCorrelationIdMdc(
    correlationId: CorrelationId?,
    block: suspend () -> T,
): T =
    if (correlationId == null) {
        block()
    } else {
        withContext(CorrelationIdMdcElement(correlationId)) { block() }
    }

/** Mirrors a [CorrelationId] into SLF4J MDC across `withContext` dispatcher switches. */
class CorrelationIdMdcElement(
    private val correlationId: CorrelationId,
) : ThreadContextElement<String?>,
    CoroutineContext.Element {
    override val key: CoroutineContext.Key<*> get() = CorrelationIdMdcElement

    override fun updateThreadContext(context: CoroutineContext): String? {
        val previous = MDC.get(CorrelationId.MDC_KEY)
        MDC.put(CorrelationId.MDC_KEY, correlationId.value)
        return previous
    }

    override fun restoreThreadContext(
        context: CoroutineContext,
        oldState: String?,
    ) {
        if (oldState == null) {
            MDC.remove(CorrelationId.MDC_KEY)
        } else {
            MDC.put(CorrelationId.MDC_KEY, oldState)
        }
    }

    /** [CoroutineContext.Key] for [CorrelationIdMdcElement]. */
    companion object : CoroutineContext.Key<CorrelationIdMdcElement>
}
