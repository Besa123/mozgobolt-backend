/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.modules.plugin

/** Convenience wrapper returning the acquired lease handle, or `null` when unavailable or exhausted. */
suspend fun SseConnectionLimiter.tryAcquireLease(
    userId: Long,
    sourceIpKey: String = DEFAULT_SOURCE_IP_KEY,
): SseConnectionLeaseHandle? = (acquireLease(userId, sourceIpKey) as? SseConnectionLeaseAttempt.Acquired)?.handle
