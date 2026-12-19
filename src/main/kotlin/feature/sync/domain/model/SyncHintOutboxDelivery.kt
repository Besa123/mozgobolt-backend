/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.domain.model

data class SyncHintOutboxDelivery(
    val id: Long,
    val userId: Long,
    val eventId: Long,
    val target: SyncHintDeliveryTarget,
    val leaseToken: String,
    val attemptCount: Int,
    val correlationId: String? = null,
)
