/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.domain

import java.time.Instant

/**
 * Records an irreversible, zero-PII keyed HMAC erasure tombstone in the same transaction as
 * GDPR Art. 17 account deletion so backup/PITR restores can replay erasures.
 */
fun interface ErasureTombstoneRecorder {
    /** Appends a keyed HMAC erasure tombstone for [userId] at [erasedAt]. */
    suspend fun recordUserErasure(
        userId: Long,
        erasedAt: Instant,
    )
}

/** No-op [ErasureTombstoneRecorder] default for unit tests that do not verify tombstone writes. */
object NoOpErasureTombstoneRecorder : ErasureTombstoneRecorder {
    override suspend fun recordUserErasure(
        userId: Long,
        erasedAt: Instant,
    ) = Unit
}
