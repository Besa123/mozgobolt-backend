/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicleAssignment.di

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.utility.ApplicationBackgroundScope
import com.mozgobolt.feature.company.domain.CompanyMembershipRepository
import com.mozgobolt.feature.company.domain.CompanyRepository
import com.mozgobolt.feature.compliance.domain.ComplianceService
import com.mozgobolt.feature.compliance.domain.LegalHoldChecker
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicleAssignment.data.repository.VehicleAssignmentRepositoryI
import com.mozgobolt.feature.vehicleAssignment.domain.TrackingNoticeComplianceChecker
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentRepository
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentService
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentSessionTerminator
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentTelemetryPort
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleShiftPauseService
import com.mozgobolt.feature.vehicleAssignment.service.VehicleAssignmentServiceI
import com.mozgobolt.feature.vehicleAssignment.service.VehicleAssignmentStaleSessionReaper
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHistoryOutboxRepository
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationRepository
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.provide
import io.ktor.server.plugins.di.resolve

fun Application.configureVehicleAssignmentDependencyInjection() {
    dependencies {
        provide<VehicleAssignmentRepository> { VehicleAssignmentRepositoryI() }
        provide<TrackingNoticeComplianceChecker> {
            val complianceService = resolve<ComplianceService>()
            TrackingNoticeComplianceChecker { userId, companyId ->
                complianceService.hasAcknowledgedCurrentTrackingNotice(userId, companyId)
            }
        }
        provide<VehicleAssignmentServiceI> {
            VehicleAssignmentServiceI(
                vehicleAssignmentRepository = resolve<VehicleAssignmentRepository>(),
                companyRepository = resolve<CompanyRepository>(),
                vehicleRepository = resolve<VehicleRepository>(),
                membershipRepository = resolve<CompanyMembershipRepository>(),
                syncService = resolve<SyncService>(),
                hub = resolve<VehicleLocationHub>(),
                tx = resolve<TransactionalRunner>(),
                trackingNoticeChecker = resolve<TrackingNoticeComplianceChecker>(),
                legalHoldChecker = resolve<LegalHoldChecker>(),
                vehicleLocationRepository = resolve<VehicleLocationRepository>(),
                vehicleLocationHistoryOutboxRepository = resolve<VehicleLocationHistoryOutboxRepository>(),
            )
        }
        provide<VehicleAssignmentService> { resolve<VehicleAssignmentServiceI>() }
        provide<VehicleAssignmentSessionTerminator> { resolve<VehicleAssignmentServiceI>() }
        provide<VehicleAssignmentTelemetryPort> { resolve<VehicleAssignmentServiceI>() }
        provide<VehicleShiftPauseService> { resolve<VehicleAssignmentServiceI>() }
        provide<VehicleAssignmentStaleSessionReaper> {
            VehicleAssignmentStaleSessionReaper(
                vehicleAssignmentRepository = resolve<VehicleAssignmentRepository>(),
                vehicleRepository = resolve<VehicleRepository>(),
                membershipRepository = resolve<CompanyMembershipRepository>(),
                syncService = resolve<SyncService>(),
                hub = resolve<VehicleLocationHub>(),
                tx = resolve<TransactionalRunner>(),
                backgroundScope = resolve<ApplicationBackgroundScope>(),
            )
        }
    }
}

fun Application.configureVehicleAssignmentStaleSessionReaper() {
    val reaper: VehicleAssignmentStaleSessionReaper by dependencies
    reaper.start()
}
