/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.core.domain.messaging.MessageRelay
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.vehicleTracking.domain.NoOpVehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleTrackingMetrics
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.UUID

private val logger = KotlinLogging.logger {}

// Internal, not private, so tests can assert against the exact channel name rather than
// duplicating the literal — same convention as LiveRequestParser's MAX_RADIUS_KM.
internal const val VEHICLE_LOCATION_CHANNEL = "mozgobolt:vehicle-locations"
internal const val VEHICLE_LOCATION_CHANNEL_V2 = "mozgobolt:vehicle-locations:v2"

// Holds a 300-vehicle synchronized burst while the single relay publisher drains it.
internal const val RELAY_PUBLISH_QUEUE_CAPACITY = 512
private const val LEGACY_BATCH_SERIAL_NAME =
    "com.mozgobolt.feature.vehicleTracking.service.VehicleLocationRelayMessage.Batch"
private const val LEGACY_OFFLINE_SERIAL_NAME =
    "com.mozgobolt.feature.vehicleTracking.service.VehicleLocationRelayMessage.Offline"

@Serializable
private data class VehicleLocationRelayPositionV1(
    val vehicleId: Long,
    val vendorUserId: Long,
    val latitude: Double,
    val longitude: Double,
    val recordedAt: String,
    val cellId: String,
    val assignmentId: Long?,
    val sharesLocationWithCustomers: Boolean,
    val idempotencyKey: String,
)

@Serializable
private sealed interface VehicleLocationRelayMessageV1 {
    @Serializable
    @SerialName(LEGACY_BATCH_SERIAL_NAME)
    data class Batch(
        val positions: List<VehicleLocationRelayPositionV1>,
    ) : VehicleLocationRelayMessageV1

    @Serializable
    @SerialName(LEGACY_OFFLINE_SERIAL_NAME)
    data class Offline(
        val vehicleId: Long,
        val assignmentId: Long? = null,
    ) : VehicleLocationRelayMessageV1
}

@Serializable
private data class VehicleLocationRelayPosition(
    val vehicleId: Long,
    val vendorUserId: Long,
    val latitude: Double,
    val longitude: Double,
    val recordedAt: String,
    val cellId: String,
    val assignmentId: Long?,
    val sharesLocationWithCustomers: Boolean,
    val idempotencyKey: String,
    val locationSequence: Long = 0,
    val receivedAt: String? = null,
)

/**
 * Relay messages carry ordered position batches or assignment-scoped offline signals. Offline
 * signals must reach every instance; otherwise only the instance handling unlink/end-session
 * would clear its local [InMemoryVehicleLocationHub.latestByVehicleId] entry.
 */
@Serializable
private sealed interface VehicleLocationRelayMessage {
    @Serializable
    @SerialName("Batch")
    data class Batch(
        val positions: List<VehicleLocationRelayPosition>,
    ) : VehicleLocationRelayMessage

    @Serializable
    @SerialName("Offline")
    data class Offline(
        val vehicleId: Long,
        val assignmentId: Long? = null,
    ) : VehicleLocationRelayMessage
}

private fun VehicleLocationUpdate.toRelayPosition() =
    VehicleLocationRelayPosition(
        vehicleId = vehicleId,
        vendorUserId = vendorUserId,
        latitude = latitude,
        longitude = longitude,
        recordedAt = recordedAt.toString(),
        cellId = cellId.value,
        assignmentId = assignmentId,
        sharesLocationWithCustomers = sharesLocationWithCustomers,
        idempotencyKey = idempotencyKey.toString(),
        locationSequence = locationSequence,
        receivedAt = receivedAt.toString(),
    )

private fun VehicleLocationRelayPosition.toV1() =
    VehicleLocationRelayPositionV1(
        vehicleId = vehicleId,
        vendorUserId = vendorUserId,
        latitude = latitude,
        longitude = longitude,
        recordedAt = recordedAt,
        cellId = cellId,
        assignmentId = assignmentId,
        sharesLocationWithCustomers = sharesLocationWithCustomers,
        idempotencyKey = idempotencyKey,
    )

private fun VehicleLocationRelayPosition.toDomain() =
    VehicleLocationUpdate(
        vehicleId = vehicleId,
        vendorUserId = vendorUserId,
        latitude = latitude,
        longitude = longitude,
        recordedAt = Instant.parse(recordedAt),
        cellId = CellId(cellId),
        assignmentId = assignmentId,
        sharesLocationWithCustomers = sharesLocationWithCustomers,
        idempotencyKey = UUID.fromString(idempotencyKey),
        locationSequence = locationSequence,
        receivedAt = receivedAt?.let(Instant::parse) ?: Instant.parse(recordedAt),
    )

private fun VehicleLocationRelayMessage.toV1(): VehicleLocationRelayMessageV1 =
    when (this) {
        is VehicleLocationRelayMessage.Batch -> {
            VehicleLocationRelayMessageV1.Batch(positions.map(VehicleLocationRelayPosition::toV1))
        }

        is VehicleLocationRelayMessage.Offline -> {
            VehicleLocationRelayMessageV1.Offline(vehicleId, assignmentId)
        }
    }

private fun VehicleLocationRelayPositionV1.toDomain() =
    VehicleLocationUpdate(
        vehicleId = vehicleId,
        vendorUserId = vendorUserId,
        latitude = latitude,
        longitude = longitude,
        recordedAt = Instant.parse(recordedAt),
        cellId = CellId(cellId),
        assignmentId = assignmentId,
        sharesLocationWithCustomers = sharesLocationWithCustomers,
        idempotencyKey = UUID.fromString(idempotencyKey),
        receivedAt = Instant.parse(recordedAt),
    )

private fun List<VehicleLocationUpdate>.latestPerVehicle(): List<VehicleLocationUpdate> {
    val latestByVehicle = LinkedHashMap<Long, VehicleLocationUpdate>()
    for (update in this) {
        latestByVehicle.remove(update.vehicleId)
        latestByVehicle[update.vehicleId] = update
    }
    return latestByVehicle.values.toList()
}

private data class RelayedLocationMessage(
    val payload: String,
    val isVersion2: Boolean,
)

private data class RelayPublication(
    val message: VehicleLocationRelayMessage,
    val failureContext: String,
)

/** Serializes outbound relay hints through a bounded queue. */
private class VehicleLocationRelayPublisher(
    private val relay: MessageRelay,
    backgroundScope: ApplicationBackgroundScope,
    private val metrics: VehicleTrackingMetrics,
) {
    private val publications = Channel<RelayPublication>(RELAY_PUBLISH_QUEUE_CAPACITY)
    private val worker =
        backgroundScope.launch(
            context = CoroutineName("vehicle-location-relay-publisher"),
            start = CoroutineStart.LAZY,
        ) {
            for (publication in publications) {
                publish(publication)
            }
        }

    init {
        worker.invokeOnCompletion { publications.cancel() }
    }

    fun enqueue(
        message: VehicleLocationRelayMessage,
        failureContext: String,
    ) {
        worker.start()
        val publication = RelayPublication(message, failureContext)
        if (publications.trySend(publication).isFailure) metrics.recordRelayPublishDropped()
    }

    private suspend fun publish(publication: RelayPublication) {
        runSuspendCatching {
            relay.publish(VEHICLE_LOCATION_CHANNEL, Json.encodeToString(publication.message.toV1()))
        }.onError { failure ->
            logger.warn(failure) { "Failed to relay ${publication.failureContext}; other instances may miss it" }
        }
        runSuspendCatching {
            relay.publish(VEHICLE_LOCATION_CHANNEL_V2, Json.encodeToString(publication.message))
        }.onError { failure ->
            logger.warn(failure) {
                "Failed to relay versioned ${publication.failureContext}; other instances may miss it"
            }
        }
    }
}

/**
 * Adds cross-instance Pub/Sub to the local [VehicleLocationHub]. Each batch relays only its final
 * accepted position per vehicle; the origin still returns every accepted point for history.
 * Pub/Sub hints are volatile: a full bounded queue drops the newest hint, and PostgreSQL
 * reconciliation can rebuild remote state from persisted history. [start] and [stop] manage the
 * inbound subscription; the publisher worker belongs to the application background scope.
 */
class RedisRelayVehicleLocationHub(
    private val delegate: VehicleLocationHub,
    private val relay: MessageRelay,
    private val backgroundScope: ApplicationBackgroundScope,
    private val metrics: VehicleTrackingMetrics = NoOpVehicleTrackingMetrics,
) : VehicleLocationHub by delegate {
    private var job: Job? = null
    private val publisher = VehicleLocationRelayPublisher(relay, backgroundScope, metrics)

    override fun publish(update: VehicleLocationUpdate) {
        publishIfCurrent(update)
    }

    override fun publishIfCurrent(update: VehicleLocationUpdate): Boolean {
        if (!delegate.publishIfCurrent(update)) return false
        if (relay.isCrossInstanceRelaySupported) {
            publisher.enqueue(
                VehicleLocationRelayMessage.Batch(listOf(update.toRelayPosition())),
                failureContext = "a vehicle location update",
            )
        }
        return true
    }

    override fun publishBatchIfCurrent(updates: List<VehicleLocationUpdate>): List<VehicleLocationUpdate> {
        val acceptedUpdates = delegate.publishBatchIfCurrent(updates)
        if (relay.isCrossInstanceRelaySupported && acceptedUpdates.isNotEmpty()) {
            val positions = acceptedUpdates.latestPerVehicle().map(VehicleLocationUpdate::toRelayPosition)
            publisher.enqueue(
                VehicleLocationRelayMessage.Batch(positions),
                failureContext = "a vehicle location batch",
            )
        }
        return acceptedUpdates
    }

    override fun markOffline(vehicleId: Long) {
        delegate.markOffline(vehicleId)
        if (relay.isCrossInstanceRelaySupported) {
            publisher.enqueue(
                VehicleLocationRelayMessage.Offline(vehicleId),
                failureContext = "a vehicle offline signal",
            )
        }
    }

    override fun markOffline(
        vehicleId: Long,
        assignmentId: Long,
    ): Boolean {
        if (!delegate.markOffline(vehicleId, assignmentId)) return false
        if (relay.isCrossInstanceRelaySupported) {
            publisher.enqueue(
                VehicleLocationRelayMessage.Offline(vehicleId, assignmentId),
                failureContext = "a vehicle offline signal",
            )
        }
        return true
    }

    @Synchronized
    fun start() {
        if (!relay.isCrossInstanceRelaySupported || job?.isActive == true) return

        val updates =
            merge(
                relay.subscribe(VEHICLE_LOCATION_CHANNEL).map { RelayedLocationMessage(it, isVersion2 = false) },
                relay.subscribe(VEHICLE_LOCATION_CHANNEL_V2).map { RelayedLocationMessage(it, isVersion2 = true) },
            )
        job =
            backgroundScope.launch(CoroutineName("vehicle-location-relay-subscriber")) {
                updates.collect { message ->
                    if (message.isVersion2) {
                        processVersion2Message(message.payload)
                    } else {
                        processVersion1Message(message.payload)
                    }
                }
            }
    }

    private suspend fun processVersion1Message(raw: String) {
        val decodeResult = runSuspendCatching { Json.decodeFromString<VehicleLocationRelayMessageV1>(raw) }
        decodeResult.onSuccess { message ->
            when (message) {
                is VehicleLocationRelayMessageV1.Batch -> {
                    delegate.publishBatchIfCurrent(message.positions.map(VehicleLocationRelayPositionV1::toDomain))
                }

                is VehicleLocationRelayMessageV1.Offline -> {
                    message.assignmentId?.let { assignmentId ->
                        delegate.markOffline(message.vehicleId, assignmentId)
                    } ?: delegate.markOffline(message.vehicleId)
                }
            }
        }
        decodeResult.onError { failure ->
            logger.warn(failure) { "Failed to process a legacy relayed vehicle location update; skipping" }
        }
    }

    private suspend fun processVersion2Message(raw: String) {
        val decodeResult = runSuspendCatching { Json.decodeFromString<VehicleLocationRelayMessage>(raw) }
        decodeResult.onSuccess { message ->
            when (message) {
                is VehicleLocationRelayMessage.Batch -> {
                    delegate.publishBatchIfCurrent(message.positions.map(VehicleLocationRelayPosition::toDomain))
                }

                is VehicleLocationRelayMessage.Offline -> {
                    message.assignmentId?.let { assignmentId ->
                        delegate.markOffline(message.vehicleId, assignmentId)
                    } ?: delegate.markOffline(message.vehicleId)
                }
            }
        }
        decodeResult.onError { failure ->
            logger.warn(failure) { "Failed to process a versioned relayed vehicle location update; skipping" }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    suspend fun awaitSubscriptionReady() {
        if (relay.isCrossInstanceRelaySupported) {
            relay.awaitSubscription(VEHICLE_LOCATION_CHANNEL)
            relay.awaitSubscription(VEHICLE_LOCATION_CHANNEL_V2)
        }
    }
}
