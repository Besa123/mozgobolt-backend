/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.data

/** Narrow seam around PubNub SDK operations so sync policy remains provider-independent. */
interface PubNubSyncClient : AutoCloseable {
    suspend fun publish(
        channel: String,
        message: Map<String, String>,
    )

    suspend fun grantReadToken(
        channel: String,
        authorizedUserId: String,
        ttlMinutes: Int,
    ): String
}
