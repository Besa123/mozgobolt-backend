/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.domain.model

data class PubNubSyncAccess(
    val subscribeKey: String,
    val userId: String,
    val channel: String,
    val token: String,
    val ttlMinutes: Int,
)
