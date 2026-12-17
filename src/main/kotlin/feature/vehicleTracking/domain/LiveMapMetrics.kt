/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.domain

/** Operational measurements for live-map publication and relay delivery. */
interface LiveMapMetrics {
    /**
     * Records updates and per-connection candidates in the query groups reached by one live-map
     * publish call. Identical viewports share one radius filter.
     *
     * @param updateCount positive number of submitted updates
     * @param acceptedUpdateCount accepted updates, between zero and [updateCount]
     * @param subscriberCandidates non-negative number of connections in candidate query groups
     * @param elapsedNanos non-negative duration of the publish call
     */
    fun recordLiveMapPublication(
        updateCount: Int,
        acceptedUpdateCount: Int,
        subscriberCandidates: Int,
        elapsedNanos: Long,
    )

    /** Records a relay message dropped because the bounded cross-instance publisher could not accept it. */
    fun recordRelayPublishDropped()

    /** Records a live-map subscription opening on this instance. */
    fun liveMapSubscriberOpened()

    /** Records a live-map subscription closing on this instance. */
    fun liveMapSubscriberClosed()
}
