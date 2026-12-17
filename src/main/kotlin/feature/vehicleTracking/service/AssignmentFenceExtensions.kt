/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleTracking.service

/** Returns this fence's last accepted sequence when it belongs to [assignmentId], otherwise `0`. */
internal fun InMemoryVehicleLocationHub.AssignmentFence.lastLocationSequenceFor(assignmentId: Long): Long =
    if (this.assignmentId == assignmentId) lastLocationSequence else 0L
