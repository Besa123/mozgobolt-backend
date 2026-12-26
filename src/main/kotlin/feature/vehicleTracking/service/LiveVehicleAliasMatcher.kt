/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

import com.mozgobolt.feature.vehicleTracking.domain.CellIndexer
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import com.mozgobolt.feature.vehicleTracking.domain.SphericalPoint
import com.mozgobolt.feature.vehicleTracking.domain.SphericalRadius
import com.mozgobolt.feature.vehicleTracking.domain.buyerVisiblePoint
import com.mozgobolt.feature.vehicleTracking.domain.model.CellId
import com.mozgobolt.feature.vehicleTracking.domain.model.VehicleLocationUpdate
import java.time.Instant

internal fun InMemoryVehicleLocationHub.findActiveVehicleIdByAliasLocked(
    alias: String,
    codec: LiveVehicleAliasCodec,
    currentBucket: Instant,
    previousBucket: Instant,
): Long? {
    for (published in latestByVehicleId.values) {
        if (published.buyerLocation == null) continue
        if (
            matchesLiveVehicleAlias(
                update = published.update,
                alias = alias,
                codec = codec,
                currentBucket = currentBucket,
                previousBucket = previousBucket,
            )
        ) {
            return published.update.vehicleId
        }
    }
    return null
}

private fun matchesLiveVehicleAlias(
    update: VehicleLocationUpdate,
    alias: String,
    codec: LiveVehicleAliasCodec,
    currentBucket: Instant,
    previousBucket: Instant,
): Boolean {
    val currentAlias =
        codec.encode(vehicleId = update.vehicleId, assignmentId = update.assignmentId, asOf = currentBucket)
    if (currentAlias == alias) return true
    val previousAlias =
        codec.encode(vehicleId = update.vehicleId, assignmentId = update.assignmentId, asOf = previousBucket)
    return previousAlias == alias
}

internal fun VehicleLocationUpdate.isOlderLocationUpdateThan(previous: VehicleLocationUpdate?): Boolean {
    val sameAssignmentPrevious = previous?.takeIf { it.assignmentId == assignmentId } ?: return false
    return hasLocationSequenceBefore(sameAssignmentPrevious)
}

private fun VehicleLocationUpdate.hasLocationSequenceBefore(previous: VehicleLocationUpdate): Boolean =
    when {
        previous.locationSequence > 0 && locationSequence == 0L -> {
            true
        }

        previous.locationSequence > 0 && locationSequence > 0 -> {
            locationSequence < previous.locationSequence ||
                (locationSequence == previous.locationSequence && !hasSameLocationTelemetryAs(previous))
        }

        locationSequence > 0 && previous.locationSequence == 0L -> {
            false
        }

        else -> {
            recordedAt.isBefore(previous.recordedAt)
        }
    }

private fun VehicleLocationUpdate.hasSameLocationTelemetryAs(previous: VehicleLocationUpdate): Boolean =
    idempotencyKey == previous.idempotencyKey &&
        vehicleId == previous.vehicleId &&
        vendorUserId == previous.vendorUserId &&
        assignmentId == previous.assignmentId &&
        locationSequence == previous.locationSequence

internal fun InMemoryVehicleLocationHub.AssignmentFence?.rejectsLocationUpdate(
    update: VehicleLocationUpdate,
): Boolean {
    if (this == null) return false
    val updateAssignmentId = update.assignmentId ?: return true

    return when {
        updateAssignmentId < assignmentId -> true
        updateAssignmentId > assignmentId -> false
        isEnded -> true
        update.locationSequence == 0L -> lastLocationSequence > 0L
        else -> update.locationSequence <= lastLocationSequence
    }
}

internal fun VehicleLocationUpdate.toBuyerVisibleLocation(
    cellIndexer: CellIndexer,
): InMemoryVehicleLocationHub.BuyerVisibleLocation {
    val point = buyerVisiblePoint(latitude, longitude)
    val publicUpdate =
        if (point.latitude == latitude && point.longitude == longitude) {
            this
        } else {
            copy(
                latitude = point.latitude,
                longitude = point.longitude,
                cellId = cellIndexer.cellFor(point.latitude, point.longitude),
            )
        }
    return InMemoryVehicleLocationHub.BuyerVisibleLocation(
        publicUpdate,
        SphericalPoint.fromDegrees(point.latitude, point.longitude),
    )
}

internal fun InMemoryVehicleLocationHub.snapshotNearLocked(
    latitude: Double,
    longitude: Double,
    radiusKm: Double,
    cells: Set<CellId>,
): List<VehicleLocationUpdate> {
    val candidates = ArrayList<VehicleLocationUpdate>()
    val radius = SphericalRadius(latitude, longitude, radiusKm)
    for (cell in cells) {
        val vehicleIds = publiclyVisibleVehicleIdsByCell[cell] ?: continue
        collectCellCandidatesLocked(
            cell = cell,
            vehicleIds = vehicleIds,
            radius = radius,
            candidates = candidates,
        )
    }
    return candidates
}

private fun InMemoryVehicleLocationHub.collectCellCandidatesLocked(
    cell: CellId,
    vehicleIds: Set<Long>,
    radius: SphericalRadius,
    candidates: MutableList<VehicleLocationUpdate>,
) {
    for (vehicleId in vehicleIds) {
        val location = latestByVehicleId[vehicleId]?.buyerLocation ?: continue
        if (location.update.cellId == cell && radius.contains(location.point)) {
            candidates.add(location.update)
        }
    }
}

internal fun InMemoryVehicleLocationHub.indexPublicLocationLocked(
    update: VehicleLocationUpdate,
    previous: VehicleLocationUpdate?,
) {
    if (previous != null && previous.cellId != update.cellId) {
        removePublicVehicleFromCellLocked(previous.cellId, update.vehicleId)
    }
    publiclyVisibleVehicleIdsByCell.getOrPut(update.cellId) { HashSet() }.add(update.vehicleId)
}

internal fun InMemoryVehicleLocationHub.removePublicVehicleFromCellLocked(
    cellId: CellId,
    vehicleId: Long,
) {
    val vehicleIds = publiclyVisibleVehicleIdsByCell[cellId] ?: return
    vehicleIds.remove(vehicleId)
    if (vehicleIds.isEmpty()) publiclyVisibleVehicleIdsByCell.remove(cellId)
}
