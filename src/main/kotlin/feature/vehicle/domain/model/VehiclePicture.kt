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

/** Result of a conditional viewer picture fetch (`304 Not Modified` without reading bytes vs `200 OK`). */
sealed interface VehiclePictureResult {
    /** Current ETag version of the vehicle owning the picture. */
    val version: Long

    /** Returned when the client's `If-None-Match` already matches [version], avoiding a storage read. */
    data class NotModified(
        override val version: Long,
    ) : VehiclePictureResult

    /** Returned when picture bytes were read from storage. */
    data class Content(
        val picture: VehiclePicture,
    ) : VehiclePictureResult {
        override val version: Long
            get() = picture.version
    }
}
