/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.observability

import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.CoroutineContext

private const val AUDIT_IP_HASH_DOMAIN = "mozgo-audit-source-ip-v1:"
private const val HMAC_SHA256_ALGORITHM = "HmacSHA256"
private const val MAX_REQUEST_ID_LENGTH = 128

private val AUDIT_CONTEXT_THREAD_LOCAL = ThreadLocal<AuditRequestContext?>()

/**
 * Pure, immutable request forensics metadata attached to security audit log entries.
 * Never holds raw IP addresses — [sourceIpHash] is always a keyed HMAC-SHA256 hex digest.
 */
data class AuditRequestContext(
    /** Sanitized request/correlation identifier, or `null` when absent. */
    val requestId: String?,
    /** Keyed HMAC digest of the canonicalized source IP key, or `null` when absent. */
    val sourceIpHash: String?,
)

/** Computes domain-separated keyed HMAC-SHA256 digests of canonical source IP keys for audit forensics. */
class AuditSourceIpHasher(
    hmacKey: String,
) {
    private val keySpec: SecretKeySpec
    private val macThreadLocal: ThreadLocal<Mac>

    init {
        require(hmacKey.isNotBlank()) { "Audit source-IP HMAC key must not be blank" }
        keySpec = SecretKeySpec(hmacKey.toByteArray(Charsets.UTF_8), HMAC_SHA256_ALGORITHM)
        macThreadLocal =
            ThreadLocal.withInitial {
                Mac.getInstance(HMAC_SHA256_ALGORITHM).apply { init(keySpec) }
            }
    }

    /** Returns a 64-char lowercase hex HMAC-SHA256 digest of [canonicalSourceIpKey]. */
    fun hash(canonicalSourceIpKey: String): String {
        val payload = "$AUDIT_IP_HASH_DOMAIN$canonicalSourceIpKey".toByteArray(Charsets.UTF_8)
        return macThreadLocal.get().doFinal(payload).toHexString()
    }
}

/** Propagates [context] across coroutine dispatchers and into synchronous thread-local readers. */
class AuditRequestContextElement(
    /** Immutable forensics metadata for the active request. */
    val context: AuditRequestContext,
) : ThreadContextElement<AuditRequestContext?>,
    CoroutineContext.Element {
    override val key: CoroutineContext.Key<*> get() = AuditRequestContextElement

    override fun updateThreadContext(context: CoroutineContext): AuditRequestContext? {
        val previous = AUDIT_CONTEXT_THREAD_LOCAL.get()
        AUDIT_CONTEXT_THREAD_LOCAL.set(this.context)
        return previous
    }

    override fun restoreThreadContext(
        context: CoroutineContext,
        oldState: AuditRequestContext?,
    ) {
        if (oldState == null) {
            AUDIT_CONTEXT_THREAD_LOCAL.remove()
        } else {
            AUDIT_CONTEXT_THREAD_LOCAL.set(oldState)
        }
    }

    /** [CoroutineContext.Key] for [AuditRequestContextElement]. */
    companion object : CoroutineContext.Key<AuditRequestContextElement>
}

/**
 * Returns the active [AuditRequestContext] from the current coroutine context, or `null` outside
 * an audited request scope.
 */
@Suppress("RedundantSuspendModifier") // currentCoroutineContext() is a suspend intrinsic missed by Detekt K1.
suspend fun currentAuditRequestContext(): AuditRequestContext? =
    currentCoroutineContext()[AuditRequestContextElement]?.context

/**
 * Returns the active [AuditRequestContext] mirrored onto the current thread by
 * [AuditRequestContextElement], for synchronous persistence boundaries inside `tx.transactional`.
 */
internal fun currentAuditRequestContextFromThread(): AuditRequestContext? = AUDIT_CONTEXT_THREAD_LOCAL.get()

/** Runs [block] with [auditContext] installed in the coroutine context and thread-local mirror. */
suspend fun <T> withAuditRequestContext(
    auditContext: AuditRequestContext?,
    block: suspend () -> T,
): T =
    if (auditContext == null) {
        block()
    } else {
        withContext(AuditRequestContextElement(auditContext)) { block() }
    }

/** Strips ISO control characters, trims whitespace, and bounds [raw] to [maxLength]. */
internal fun sanitizeAuditToken(
    raw: String?,
    maxLength: Int = MAX_REQUEST_ID_LENGTH,
): String? {
    if (raw == null) return null
    val cleaned =
        buildString(raw.length.coerceAtMost(maxLength)) {
            for (ch in raw) {
                if (!ch.isISOControl() && length < maxLength) {
                    append(ch)
                }
            }
        }.trim()
    return cleaned.takeIf { it.isNotEmpty() }
}
