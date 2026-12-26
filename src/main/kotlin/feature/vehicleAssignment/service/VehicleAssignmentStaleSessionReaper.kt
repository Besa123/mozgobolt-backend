/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.core.utility.defaultPerHostJitter
import com.mozgobolt.core.utility.functions.runSuspendCatching
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.model.CompanyRole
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
private const val DEFAULT_MAX_BATCHES_PER_RUN = 20
private const val REAPER_JITTER_DIVISOR = 10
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
    private val maxBatchesPerRun: Int = DEFAULT_MAX_BATCHES_PER_RUN,
    private val initialDelay: Duration = defaultPerHostJitter(checkInterval / 2),
    private val sweepJitter: () -> Duration = { defaultPerHostJitter(checkInterval / REAPER_JITTER_DIVISOR) },
) {
    init {
        require(checkInterval.isFinite() && checkInterval > Duration.ZERO) {
            "Stale assignment check interval must be finite and positive"
        }
        require(inactivityWindow.isFinite() && inactivityWindow > Duration.ZERO) {
            "Stale assignment inactivity window must be finite and positive"
        }
        require(maxBatchesPerRun > 0) { "Stale assignment max batches per run must be positive" }
        require(initialDelay.isFinite() && initialDelay >= Duration.ZERO) {
            "Stale assignment initial delay must be finite and non-negative"
        }
    }

    private var job: Job? = null

    @Synchronized
    fun start() {
        if (job?.isActive == true) return

        job =
            backgroundScope.launch(CoroutineName("vehicle-assignment-stale-session-reaper")) {
                if (initialDelay > Duration.ZERO) {
                    delay(initialDelay)
                }
                while (isActive) {
                    val jitter = sweepJitter().coerceAtLeast(Duration.ZERO)
                    delay(checkInterval + jitter)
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

    private data class ReapBatch(
        val scanned: Int,
        val ended: List<VehicleAssignment>,
    )

    /**
     * Drains stale assignments in bounded batches. Each batch is one transaction; a short batch
     * means the backlog is exhausted for this tick. `SKIP LOCKED` in the repository prevents one
     * instance holding a row from stalling another instance's whole batch.
     */
    suspend fun expireStaleAssignments(): Int {
        var endedTotal = 0
        var batches = 0
        while (batches < maxBatchesPerRun) {
            val batch = reapNextBatch()
            endedTotal += batch.ended.size
            batches++
            if (batch.scanned < STALE_ASSIGNMENT_BATCH_SIZE) break
        }
        return endedTotal
    }

    private suspend fun reapNextBatch(): ReapBatch {
        val batch =
            tx.transactional {
                setSystemRlsScopeInCurrentTransaction()
                val staleCutoff =
                    vehicleAssignmentRepository
                        .currentDatabaseTime()
                        .minus(inactivityWindow.toJavaDuration())
                val staleAssignments =
                    vehicleAssignmentRepository.findStaleActiveBefore(
                        cutoff = staleCutoff,
                        limit = STALE_ASSIGNMENT_BATCH_SIZE,
                    )
                if (staleAssignments.isEmpty()) {
                    return@transactional ReapBatch(scanned = 0, ended = emptyList())
                }
                val companyIdsByVehicleId =
                    vehicleRepository.findCompanyIdsByVehicleIds(staleAssignments.map { it.vehicleId }.toSet())
                val adminUserIdsByCompanyId =
                    membershipRepository.findUserIdsForCompanies(
                        companyIds = companyIdsByVehicleId.values.toSet(),
                        role = CompanyRole.ADMIN,
                    )
                val endedAt = vehicleAssignmentRepository.currentDatabaseTime()
                val endedAssignments = mutableListOf<VehicleAssignment>()
                val syncChanges = mutableListOf<SyncChange>()
                for (assignment in staleAssignments) {
                    val pauseIntervals = vehicleAssignmentRepository.findPauseIntervals(assignment.id)
                    val shiftDurationSeconds =
                        computeShiftDurationSeconds(assignment.startedAt, endedAt, pauseIntervals)
                    if (!vehicleAssignmentRepository.endAssignment(assignment.id, endedAt, shiftDurationSeconds)) {
                        continue
                    }
                    endedAssignments += assignment.copy(endedAt = endedAt, shiftDurationSeconds = shiftDurationSeconds)

                    val adminUserIds =
                        companyIdsByVehicleId[assignment.vehicleId]
                            ?.let(adminUserIdsByCompanyId::get)
                            .orEmpty()
                    syncChanges +=
                        SyncChange.forUsers(
                            userIds = (listOf(assignment.vendorUserId) + adminUserIds).distinct(),
                            entityType = SyncEntityType.VEHICLE_ASSIGNMENT,
                            entityId = assignment.id,
                            operation = SyncOperation.UPSERT,
                        )
                }
                syncService.recordChanges(syncChanges)
                ReapBatch(scanned = staleAssignments.size, ended = endedAssignments)
            }
        batch.ended.forEach { assignment -> hub.markOffline(assignment.vehicleId, assignment.id) }
        return batch
    }
}
