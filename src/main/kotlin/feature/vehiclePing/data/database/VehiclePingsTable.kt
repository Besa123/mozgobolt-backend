/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehiclePing.data.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.feature.user.data.database.UsersTable
import com.mozgobolt.feature.vehicle.data.database.VehiclesTable
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

/** Cooldown state only: the composite key keeps the latest ping per buyer/vehicle pair. */
data object VehiclePingsTable : Table("vehicle_pings") {
    val vehicleId =
        long("vehicle_id").references(
            VehiclesTable.id,
            onDelete = ReferenceOption.CASCADE,
            onUpdate = ReferenceOption.RESTRICT,
        )
    val buyerUserId =
        long("buyer_user_id").references(
            UsersTable.id,
            onDelete = ReferenceOption.CASCADE,
            onUpdate = ReferenceOption.RESTRICT,
        )
    val sentAt = timestamptz("sent_at")
    override val primaryKey = PrimaryKey(vehicleId, buyerUserId)

    init {
        index(false, buyerUserId)
        index(false, sentAt)
        index(false, vehicleId, sentAt)
    }
}
