/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.domain.model

data class SyncPage(
    val events: List<SyncEvent>,
    val nextCursor: Long,
    val hasMore: Boolean = false,
)
