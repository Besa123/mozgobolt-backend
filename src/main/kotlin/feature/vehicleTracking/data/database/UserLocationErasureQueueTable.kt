/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.data.database

import com.mozgobolt.core.database.timestamptz
import org.jetbrains.exposed.v1.core.Table

/** Durable queue of deleted user IDs awaiting chunked asynchronous `vehicle_locations` erasure. */
object UserLocationErasureQueueTable : Table("user_location_erasure_queue") {
    val userId = long("user_id")
    val requestedAt = timestamptz("requested_at")

    override val primaryKey = PrimaryKey(userId)
}
