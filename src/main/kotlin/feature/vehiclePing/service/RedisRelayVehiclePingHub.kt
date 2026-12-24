/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehiclePing.service

import com.mozgobolt.core.domain.messaging.MessageRelay
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.vehiclePing.domain.VehiclePingHub
import com.mozgobolt.feature.vehiclePing.domain.model.VehiclePingNotification
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoBounds
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Instant

private val logger = KotlinLogging.logger {}

// Internal, not private, so tests can assert against the exact channel name rather than
// duplicating the literal — same convention as LiveRequestParser's MAX_RADIUS_KM.
internal const val VEHICLE_PING_CHANNEL = "mozgobolt:vehicle-pings"
internal const val PING_RELAY_MAX_IN_FLIGHT = 64

@Serializable
private data class VehiclePingRelayMessage(
    val vendorUserId: Long,
    val vehicleId: Long,
    val sentAt: String,
    val latitude: Double,
    val longitude: Double,
)

/**
 * Decorates an in-memory [VehiclePingHub] with cross-instance fanout over a [MessageRelay] — same
 * shape as [com.mozgobolt.feature.vehicleTracking.service.RedisRelayVehicleLocationHub], see its
 * kdoc for the full rationale. Here the relay carries [vendorUserId] alongside the notification,
 * since [VehiclePingHub.publish] takes it as a separate parameter rather than as part of
 * [VehiclePingNotification] itself — a receiving instance needs it to route into the right local,
 * per-vendor flow. Each hub instance allows at most [PING_RELAY_MAX_IN_FLIGHT] concurrent relay
 * calls; this bounds local work but does not guarantee delivery. When saturated, the cross-instance
 * copy is dropped while local delivery and the separate push path continue.
 */
class RedisRelayVehiclePingHub(
    private val delegate: VehiclePingHub,
    private val relay: MessageRelay,
    private val backgroundScope: ApplicationBackgroundScope,
) : VehiclePingHub by delegate {
    private var job: Job? = null
    private val publishPermits = Semaphore(PING_RELAY_MAX_IN_FLIGHT)

    override fun publish(
        vendorUserId: Long,
        notification: VehiclePingNotification,
    ) {
        delegate.publish(vendorUserId, notification)
        if (!relay.isCrossInstanceRelaySupported) return

        val relayMessage =
            VehiclePingRelayMessage(
                vendorUserId = vendorUserId,
                vehicleId = notification.vehicleId,
                sentAt = notification.sentAt.toString(),
                latitude = notification.latitude,
                longitude = notification.longitude,
            )

        if (!publishPermits.tryAcquire()) {
            logger.warn {
                "Dropped cross-instance ping relay because the publisher is at capacity " +
                    "(vendorUserId=$vendorUserId, vehicleId=${notification.vehicleId})"
            }
            return
        }

        val publishJob =
            backgroundScope.launch(CoroutineName("vehicle-ping-relay-publisher")) {
                runSuspendCatching { relay.publish(VEHICLE_PING_CHANNEL, Json.encodeToString(relayMessage)) }
                    .onError { logger.warn(it) { "Failed to relay a ping; other instances may miss it" } }
            }
        publishJob.invokeOnCompletion { publishPermits.release() }
    }

    @Synchronized
    fun start() {
        if (!relay.isCrossInstanceRelaySupported || job?.isActive == true) return

        val pings = relay.subscribe(VEHICLE_PING_CHANNEL)
        job =
            backgroundScope.launch(CoroutineName("vehicle-ping-relay-subscriber")) {
                pings.collect { raw ->
                    val decodeResult =
                        runSuspendCatching {
                            val message = Json.decodeFromString<VehiclePingRelayMessage>(raw)
                            require(message.vendorUserId > 0L && message.vehicleId > 0L) {
                                "Invalid relayed ping IDs"
                            }
                            require(
                                message.latitude.isFinite() &&
                                    message.latitude in GeoBounds.MIN_LATITUDE..GeoBounds.MAX_LATITUDE,
                            ) {
                                "Malformed relayed ping latitude"
                            }
                            require(
                                message.longitude.isFinite() &&
                                    message.longitude in GeoBounds.MIN_LONGITUDE..GeoBounds.MAX_LONGITUDE,
                            ) {
                                "Malformed relayed ping longitude"
                            }
                            message.vendorUserId to
                                VehiclePingNotification(
                                    vehicleId = message.vehicleId,
                                    sentAt = Instant.parse(message.sentAt),
                                    latitude = message.latitude,
                                    longitude = message.longitude,
                                )
                        }
                    decodeResult.onSuccess { (vendorUserId, notification) ->
                        delegate.publish(vendorUserId, notification)
                    }
                    decodeResult.onError { failure ->
                        logger.warn(failure) { "Failed to process a relayed ping; skipping" }
                    }
                }
            }
    }

    suspend fun awaitSubscriptionReady() {
        if (relay.isCrossInstanceRelaySupported) {
            relay.awaitSubscription(VEHICLE_PING_CHANNEL)
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }
}
