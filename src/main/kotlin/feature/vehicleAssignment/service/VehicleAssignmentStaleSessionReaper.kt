/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncChange
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleAssignment.domain.model.VehicleAssignment
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

private val logger = KotlinLogging.logger {}

private const val STALE_ASSIGNMENT_BATCH_SIZE = 100
internal val STALE_ASSIGNMENT_INACTIVITY_WINDOW = 12.hours
private val DEFAULT_CHECK_INTERVAL = 15.minutes

class VehicleAssignmentStaleSessionReaper(
    private val vehicleAssignmentRepository: VehicleAssignmentRepository,
    private val vehicleRepository: VehicleRepository,
    private val membershipRepository: CompanyMembershipRepository,
    private val syncService: SyncService,
    private val hub: VehicleLocationHub,
    private val tx: TransactionalRunner,
    private val backgroundScope: ApplicationBackgroundScope,
    private val checkInterval: Duration = DEFAULT_CHECK_INTERVAL,
    private val inactivityWindow: Duration = STALE_ASSIGNMENT_INACTIVITY_WINDOW,
) {
    init {
        require(checkInterval.isFinite() && checkInterval > Duration.ZERO) {
            "Stale assignment check interval must be finite and positive"
        }
        require(inactivityWindow.isFinite() && inactivityWindow > Duration.ZERO) {
            "Stale assignment inactivity window must be finite and positive"
        }
    }

    private var job: Job? = null

    @Synchronized
    fun start() {
        if (job?.isActive == true) return

        job =
            backgroundScope.launch(CoroutineName("vehicle-assignment-stale-session-reaper")) {
                while (isActive) {
                    delay(checkInterval)
                    runSuspendCatching { expireStaleAssignments() }
                        .onError {
                            logger.error(it) { "Failed to expire stale vehicle assignments; retrying next interval" }
                        }
                }
            }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
    }

    suspend fun expireStaleAssignments(): Int {
        val endedAssignments =
            tx.transactional {
                val staleCutoff =
                    vehicleAssignmentRepository
                        .currentDatabaseTime()
                        .minus(inactivityWindow.toJavaDuration())
                val staleAssignments =
                    vehicleAssignmentRepository.findStaleActiveBefore(
                        cutoff = staleCutoff,
                        limit = STALE_ASSIGNMENT_BATCH_SIZE,
                    )
                val companyIdsByVehicleId =
                    vehicleRepository.findCompanyIdsByVehicleIds(staleAssignments.map { it.vehicleId }.toSet())
                val memberUserIdsByCompanyId =
                    membershipRepository.findUserIdsForCompanies(companyIdsByVehicleId.values.toSet())
                val endedAt = vehicleAssignmentRepository.currentDatabaseTime()
                val endedAssignments = mutableListOf<VehicleAssignment>()
                val syncChanges = mutableListOf<SyncChange>()
                for (assignment in staleAssignments) {
                    if (!vehicleAssignmentRepository.endAssignment(assignment.id, endedAt)) continue
                    endedAssignments += assignment.copy(endedAt = endedAt)

                    val memberUserIds =
                        companyIdsByVehicleId[assignment.vehicleId]
                            ?.let(memberUserIdsByCompanyId::get)
                            .orEmpty()
                    syncChanges +=
                        SyncChange.forUsers(
                            userIds = memberUserIds + assignment.vendorUserId,
                            entityType = SyncEntityType.VEHICLE_ASSIGNMENT,
                            entityId = assignment.id,
                            operation = SyncOperation.UPSERT,
                        )
                }
                syncService.recordChanges(syncChanges)
                endedAssignments
            }
        endedAssignments.forEach { assignment -> hub.markOffline(assignment.vehicleId, assignment.id) }
        return endedAssignments.size
    }
}
