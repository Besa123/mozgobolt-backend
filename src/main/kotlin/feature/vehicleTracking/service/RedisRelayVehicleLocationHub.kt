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
import com.mozgobolt.feature.vehicleTracking.domain.model.GeoBounds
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
    val clientSequence: Long? = null,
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

    @Serializable
    @SerialName("Resume")
    data class Resume(
        val vehicleId: Long,
        val assignmentId: Long,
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
        clientSequence = clientSequence,
    )

private fun VehicleLocationRelayPosition.toDomain(): VehicleLocationUpdate {
    validateRelayCoordinates(
        latitude = latitude,
        longitude = longitude,
        cellId = cellId,
        locationSequence = locationSequence,
    )
    return VehicleLocationUpdate(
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
        clientSequence = clientSequence,
    )
}

private fun VehicleLocationRelayPositionV1.toDomain(): VehicleLocationUpdate {
    validateRelayCoordinates(
        latitude = latitude,
        longitude = longitude,
        cellId = cellId,
        locationSequence = 0L,
    )
    return VehicleLocationUpdate(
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
}

private fun validateRelayCoordinates(
    latitude: Double,
    longitude: Double,
    cellId: String,
    locationSequence: Long,
) {
    require(latitude.isFinite() && latitude in GeoBounds.MIN_LATITUDE..GeoBounds.MAX_LATITUDE) {
        "Malformed relay latitude"
    }
    require(longitude.isFinite() && longitude in GeoBounds.MIN_LONGITUDE..GeoBounds.MAX_LONGITUDE) {
        "Malformed relay longitude"
    }
    require(cellId.isNotBlank() && cellId.length <= H3CellIndexer.CELL_ADDRESS_MAX_LENGTH) {
        "Malformed relay cellId"
    }
    require(locationSequence >= 0L) {
        "Negative relay locationSequence"
    }
}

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

private sealed interface PendingVehicleRelayEvent {
    val vehicleId: Long

    data class Position(
        val position: VehicleLocationRelayPosition,
    ) : PendingVehicleRelayEvent {
        override val vehicleId: Long get() = position.vehicleId
    }

    data class Offline(
        override val vehicleId: Long,
        val assignmentId: Long?,
    ) : PendingVehicleRelayEvent
}

private data class DrainedRelayEvents(
    val events: List<PendingVehicleRelayEvent>,
    val resumes: Map<Long, Long>,
)

/**
 * Serializes outbound relay hints through a per-vehicle conflated state map so terminal
 * [PendingVehicleRelayEvent.Offline] transitions overwrite pending positions and are never
 * dropped by other vehicles' traffic.
 */
private class VehicleLocationRelayPublisher(
    private val relay: MessageRelay,
    backgroundScope: ApplicationBackgroundScope,
    private val metrics: VehicleTrackingMetrics,
    private val maxPendingPositions: Int = RELAY_PUBLISH_QUEUE_CAPACITY,
) {
    private val lock = Any()
    private val pendingByVehicle = LinkedHashMap<Long, PendingVehicleRelayEvent>()
    private val pendingResumes = LinkedHashMap<Long, Long>()
    private val wakeUp = Channel<Unit>(Channel.CONFLATED)
    private val worker =
        backgroundScope.launch(
            context = CoroutineName("vehicle-location-relay-publisher"),
            start = CoroutineStart.LAZY,
        ) {
            while (true) {
                val drained = drainPending()
                if (drained.events.isEmpty() && drained.resumes.isEmpty()) {
                    if (wakeUp.receiveCatching().isClosed) return@launch
                    continue
                }
                publishDrained(drained)
            }
        }

    init {
        worker.invokeOnCompletion { wakeUp.close() }
    }

    fun enqueuePositions(positions: List<VehicleLocationRelayPosition>) {
        if (positions.isEmpty()) return
        worker.start()
        var dropped = 0
        synchronized(lock) {
            for (position in positions) {
                val wasAccepted = offerPositionLocked(position)
                if (!wasAccepted) dropped++
            }
        }
        repeat(dropped) { metrics.recordRelayPublishDropped() }
        wakeUp.trySend(Unit)
    }

    fun enqueueOffline(
        vehicleId: Long,
        assignmentId: Long?,
    ) {
        worker.start()
        synchronized(lock) {
            if (shouldClearPendingResume(pendingResumes[vehicleId], assignmentId)) {
                pendingResumes.remove(vehicleId)
            }
            pendingByVehicle.remove(vehicleId)
            pendingByVehicle[vehicleId] = PendingVehicleRelayEvent.Offline(vehicleId, assignmentId)
        }
        wakeUp.trySend(Unit)
    }

    fun enqueueResume(
        vehicleId: Long,
        assignmentId: Long,
    ) {
        worker.start()
        synchronized(lock) {
            val offlineAssignmentId =
                (pendingByVehicle[vehicleId] as? PendingVehicleRelayEvent.Offline)?.assignmentId
            if (offlineAssignmentId != null && offlineAssignmentId <= assignmentId) {
                pendingByVehicle.remove(vehicleId)
            }
            pendingResumes[vehicleId] = assignmentId
        }
        wakeUp.trySend(Unit)
    }

    private fun shouldClearPendingResume(
        pendingResumeAssignmentId: Long?,
        offlineAssignmentId: Long?,
    ): Boolean =
        offlineAssignmentId == null ||
            (pendingResumeAssignmentId != null && pendingResumeAssignmentId <= offlineAssignmentId)

    private fun offerPositionLocked(position: VehicleLocationRelayPosition): Boolean {
        val existing = pendingByVehicle[position.vehicleId]
        if (existing is PendingVehicleRelayEvent.Offline) {
            val offlineAssignmentId = existing.assignmentId
            val isNewerShift =
                offlineAssignmentId != null &&
                    position.assignmentId != null &&
                    position.assignmentId > offlineAssignmentId
            if (!isNewerShift) return true
        }
        if (existing == null && pendingPositionCountLocked() >= maxPendingPositions) {
            return false
        }
        pendingByVehicle.remove(position.vehicleId)
        pendingByVehicle[position.vehicleId] = PendingVehicleRelayEvent.Position(position)
        return true
    }

    private fun pendingPositionCountLocked(): Int =
        pendingByVehicle.values.count { it is PendingVehicleRelayEvent.Position }

    private fun drainPending(): DrainedRelayEvents =
        synchronized(lock) {
            if (pendingByVehicle.isEmpty() && pendingResumes.isEmpty()) {
                return@synchronized DrainedRelayEvents(emptyList(), emptyMap())
            }
            val events = pendingByVehicle.values.toList().also { pendingByVehicle.clear() }
            val resumes = LinkedHashMap(pendingResumes).also { pendingResumes.clear() }
            DrainedRelayEvents(events, resumes)
        }

    private suspend fun publishDrained(drained: DrainedRelayEvents) {
        drained.events.filterIsInstance<PendingVehicleRelayEvent.Offline>().forEach { offline ->
            publishMessage(
                message = VehicleLocationRelayMessage.Offline(offline.vehicleId, offline.assignmentId),
                failureContext = "a vehicle offline signal",
            )
        }
        drained.resumes.forEach { (vehicleId, assignmentId) ->
            publishMessage(
                message = VehicleLocationRelayMessage.Resume(vehicleId, assignmentId),
                failureContext = "a vehicle resume signal",
            )
        }
        val positions = drained.events.filterIsInstance<PendingVehicleRelayEvent.Position>().map { it.position }
        if (positions.isNotEmpty()) {
            publishMessage(
                message = VehicleLocationRelayMessage.Batch(positions),
                failureContext = "a vehicle location batch",
            )
        }
    }

    private suspend fun publishMessage(
        message: VehicleLocationRelayMessage,
        failureContext: String,
    ) {
        runSuspendCatching {
            relay.publish(VEHICLE_LOCATION_CHANNEL_V2, Json.encodeToString(message))
        }.onError { failure ->
            logger.warn(failure) {
                "Failed to relay versioned $failureContext; other instances may miss it"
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
            publisher.enqueuePositions(listOf(update.toRelayPosition()))
        }
        return true
    }

    override fun publishBatchIfCurrent(updates: List<VehicleLocationUpdate>): List<VehicleLocationUpdate> {
        val acceptedUpdates = delegate.publishBatchIfCurrent(updates)
        if (relay.isCrossInstanceRelaySupported && acceptedUpdates.isNotEmpty()) {
            val positions = acceptedUpdates.latestPerVehicle().map(VehicleLocationUpdate::toRelayPosition)
            publisher.enqueuePositions(positions)
        }
        return acceptedUpdates
    }

    override fun markOffline(vehicleId: Long) {
        delegate.markOffline(vehicleId)
        if (relay.isCrossInstanceRelaySupported) {
            publisher.enqueueOffline(vehicleId = vehicleId, assignmentId = null)
        }
    }

    override fun markOffline(
        vehicleId: Long,
        assignmentId: Long,
    ): Boolean {
        if (!delegate.markOffline(vehicleId, assignmentId)) return false
        if (relay.isCrossInstanceRelaySupported) {
            publisher.enqueueOffline(vehicleId = vehicleId, assignmentId = assignmentId)
        }
        return true
    }

    override fun resumeAssignment(
        vehicleId: Long,
        assignmentId: Long,
    ) {
        delegate.resumeAssignment(vehicleId, assignmentId)
        if (relay.isCrossInstanceRelaySupported) {
            publisher.enqueueResume(vehicleId = vehicleId, assignmentId = assignmentId)
        }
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

    private sealed interface DecodedRelayAction {
        data class Batch(
            val positions: List<VehicleLocationUpdate>,
        ) : DecodedRelayAction

        data class Offline(
            val vehicleId: Long,
            val assignmentId: Long?,
        ) : DecodedRelayAction

        data class Resume(
            val vehicleId: Long,
            val assignmentId: Long,
        ) : DecodedRelayAction
    }

    private suspend fun processVersion1Message(raw: String) {
        val decodeResult =
            runSuspendCatching {
                when (val message = Json.decodeFromString<VehicleLocationRelayMessageV1>(raw)) {
                    is VehicleLocationRelayMessageV1.Batch -> {
                        DecodedRelayAction.Batch(message.positions.map(VehicleLocationRelayPositionV1::toDomain))
                    }

                    is VehicleLocationRelayMessageV1.Offline -> {
                        DecodedRelayAction.Offline(message.vehicleId, message.assignmentId)
                    }
                }
            }
        decodeResult.fold(
            onSuccess = ::applyDecodedAction,
            onError = { failure ->
                logger.warn(failure) { "Failed to process a legacy relayed vehicle location update; skipping" }
            },
        )
    }

    private suspend fun processVersion2Message(raw: String) {
        val decodeResult =
            runSuspendCatching {
                when (val message = Json.decodeFromString<VehicleLocationRelayMessage>(raw)) {
                    is VehicleLocationRelayMessage.Batch -> {
                        DecodedRelayAction.Batch(message.positions.map(VehicleLocationRelayPosition::toDomain))
                    }

                    is VehicleLocationRelayMessage.Offline -> {
                        DecodedRelayAction.Offline(message.vehicleId, message.assignmentId)
                    }

                    is VehicleLocationRelayMessage.Resume -> {
                        DecodedRelayAction.Resume(message.vehicleId, message.assignmentId)
                    }
                }
            }
        decodeResult.fold(
            onSuccess = ::applyDecodedAction,
            onError = { failure ->
                logger.warn(failure) { "Failed to process a versioned relayed vehicle location update; skipping" }
            },
        )
    }

    private fun applyDecodedAction(action: DecodedRelayAction) {
        when (action) {
            is DecodedRelayAction.Batch -> {
                delegate.publishBatchIfCurrent(action.positions)
            }

            is DecodedRelayAction.Offline -> {
                action.assignmentId?.let { assignmentId ->
                    delegate.markOffline(action.vehicleId, assignmentId)
                } ?: delegate.markOffline(action.vehicleId)
            }

            is DecodedRelayAction.Resume -> {
                delegate.resumeAssignment(action.vehicleId, action.assignmentId)
            }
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
