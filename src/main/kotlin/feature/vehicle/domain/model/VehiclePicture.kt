/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.domain.model

/** Raw vehicle picture bytes paired with the owning vehicle's ETag version. */
data class VehiclePicture(
    val bytes: ByteArray,
    val version: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VehiclePicture) return false
        return version == other.version && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + version.hashCode()
        return result
    }
}
