/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehiclePing.service

import com.mozgobolt.core.utility.functions.bracket
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingHub
import com.mozgobolt.feature.vehiclePing.domain.model.VehiclePingNotification
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow

private const val BROADCAST_BUFFER_CAPACITY = 64

private fun newBroadcastFlow() =
    MutableSharedFlow<VehiclePingNotification>(
        replay = 0,
        extraBufferCapacity = BROADCAST_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

/**
 * [VehiclePingHub] keyed by vendor user id and backed by one bounded `MutableSharedFlow` per
 * recipient, since a ping has exactly one intended recipient rather than every buyer watching a
 * region.
 *
 * The registry contains only vendors who have connected since the last maintenance sweep. Flow
 * registration and the active-subscriber count share one lock, so a sweep cannot detach a cold
 * subscription between lookup and collection.
 */
class InMemoryVehiclePingHub : VehiclePingHub {
    private class VendorChannel {
        val flow = newBroadcastFlow()
        var subscriberCount = 0
    }

    private val channelsLock = Any()
    private val channels = mutableMapOf<Long, VendorChannel>()

    internal val activeVendorChannelCount: Int
        get() = synchronized(channelsLock) { channels.size }

    internal fun activeSubscriberCountForVendor(vendorUserId: Long): Int =
        synchronized(channelsLock) { channels[vendorUserId]?.subscriberCount ?: 0 }

    override fun publish(
        vendorUserId: Long,
        notification: VehiclePingNotification,
    ) {
        // No-op if this vendor has never subscribed — nothing to create a flow for yet, and
        // nothing durable backs a ping, so a vendor who isn't connected right now simply misses
        // it (see VehiclePingHub's kdoc).
        val channel = synchronized(channelsLock) { channels[vendorUserId] }
        channel?.run { flow.tryEmit(notification) }
    }

    override fun subscribe(vendorUserId: Long): Flow<VehiclePingNotification> =
        flow {
            bracket(
                acquire = {
                    synchronized(channelsLock) {
                        channels
                            .getOrPut(vendorUserId) { VendorChannel() }
                            .also { it.subscriberCount++ }
                    }
                },
                release = { channel ->
                    synchronized(channelsLock) {
                        channel.subscriberCount--
                        if (channel.subscriberCount == 0 && channels[vendorUserId] === channel) {
                            channels.remove(vendorUserId)
                        }
                    }
                },
            ) { channel ->
                channel.flow.collect { emit(it) }
            }
        }

    /** Removes idle channels while holding the same lock used by subscription registration. */
    internal fun sweepIdleFlows() {
        synchronized(channelsLock) {
            val channelsIterator = channels.entries.iterator()
            while (channelsIterator.hasNext()) {
                if (channelsIterator.next().value.subscriberCount == 0) channelsIterator.remove()
            }
        }
    }
}
