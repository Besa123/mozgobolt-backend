/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.feature.vehicleTracking.domain.CellIndexer
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoBounds
import kotlin.math.roundToLong

/**
 * Bounded LRU cache of conservative H3 cell covers keyed by a rounded geographic bucket and
 * effective radius. Neighboring queries in the same bucket share candidate H3 coverage while
 * retaining their exact center for final spherical filtering.
 */
internal class NearbySpatialCoverageCache(
    private val cellIndexer: CellIndexer,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private data class BucketKey(
        val latBucket: Long,
        val lonBucket: Long,
        val radiusKm: Double,
    )

    private val lock = Any()
    private val cache =
        object : LinkedHashMap<BucketKey, Set<CellId>>(maxEntries, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<BucketKey, Set<CellId>>?): Boolean =
                size > maxEntries
        }

    fun cellsFor(
        latitude: Double,
        longitude: Double,
        radiusKm: Double,
    ): Set<CellId> {
        val latBucket = (latitude / BUCKET_STEP_DEGREES).roundToLong()
        val lonBucket = (longitude / BUCKET_STEP_DEGREES).roundToLong()
        val key = BucketKey(latBucket, lonBucket, radiusKm)

        synchronized(lock) {
            cache[key]?.let { return it }
        }

        val roundedLat = (latBucket * BUCKET_STEP_DEGREES).coerceIn(GeoBounds.MIN_LATITUDE, GeoBounds.MAX_LATITUDE)
        val roundedLon = (lonBucket * BUCKET_STEP_DEGREES).coerceIn(GeoBounds.MIN_LONGITUDE, GeoBounds.MAX_LONGITUDE)
        val computed =
            cellIndexer
                .cellsWithin(roundedLat, roundedLon, radiusKm + MAX_CENTER_DISPLACEMENT_KM)
                .toSet()

        synchronized(lock) {
            return cache.getOrPut(key) { computed }
        }
    }

    companion object {
        const val BUCKET_STEP_DEGREES = 0.01

        // Upper bound on spherical distance between any point and its 0.01° rounded bucket center:
        // sqrt(2) * 0.005° * 111.32 km/° ≈ 0.787 km.
        const val MAX_CENTER_DISPLACEMENT_KM = 0.8

        const val DEFAULT_MAX_ENTRIES = 1024
    }
}
