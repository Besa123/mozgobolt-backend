/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.sync.service

import com.mozgobolt.core.utility.functions.bracket
import com.mozgobolt.feature.sync.domain.SyncEventHub
import com.mozgobolt.feature.sync.domain.model.SyncHint
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

class InMemorySyncEventHub : SyncEventHub {
    private class SubscriberSlot {
        private val lock = Any()
        private val wakeups = Channel<Unit>(Channel.CONFLATED)
        private var pending: SyncHint? = null

        fun offer(hint: SyncHint) {
            synchronized(lock) {
                pending = pending?.conflateWith(hint) ?: hint
            }
            wakeups.trySend(Unit)
        }

        suspend fun drain(emitHint: suspend (SyncHint) -> Unit) {
            while (true) {
                val next =
                    synchronized(lock) {
                        pending.also { pending = null }
                    }
                if (next != null) {
                    emitHint(next)
                } else if (wakeups.receiveCatching().isClosed) {
                    return
                }
            }
        }

        fun close() {
            wakeups.close()
        }
    }

    private val channelsLock = Any()
    private val subscribersByUser = mutableMapOf<Long, MutableSet<SubscriberSlot>>()

    internal val activeUserChannelCount: Int
        get() = synchronized(channelsLock) { subscribersByUser.size }

    internal fun activeSubscriberCountForUser(userId: Long): Int =
        synchronized(channelsLock) { subscribersByUser[userId]?.size ?: 0 }

    override fun publish(
        userId: Long,
        eventId: Long,
        originDeviceId: String?,
    ) {
        val slots = synchronized(channelsLock) { subscribersByUser[userId]?.toList() } ?: return
        val hint = SyncHint(eventId, originDeviceId)
        slots.forEach { slot -> slot.offer(hint) }
    }

    override fun subscribe(userId: Long): Flow<SyncHint> =
        flow {
            bracket(
                acquire = {
                    SubscriberSlot().also { slot ->
                        synchronized(channelsLock) {
                            subscribersByUser.getOrPut(userId) { LinkedHashSet() }.add(slot)
                        }
                    }
                },
                release = { slot ->
                    slot.close()
                    synchronized(channelsLock) {
                        val userSlots = subscribersByUser[userId]
                        if (userSlots != null) {
                            userSlots.remove(slot)
                            if (userSlots.isEmpty()) subscribersByUser.remove(userId)
                        }
                    }
                },
            ) { slot ->
                slot.drain { hint -> emit(hint) }
            }
        }
}

private fun SyncHint.conflateWith(incoming: SyncHint): SyncHint {
    val latestEventId = maxOf(eventId, incoming.eventId)
    val coalescedOrigin =
        if (originDeviceId != null && originDeviceId == incoming.originDeviceId) {
            originDeviceId
        } else {
            null
        }
    return SyncHint(eventId = latestEventId, originDeviceId = coalescedOrigin)
}
