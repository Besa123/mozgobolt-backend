/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.di

import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.allowedPictureHosts
import com.mozgobolt.feature.vehicle.data.repository.VehicleRepositoryI
import com.mozgobolt.feature.vehicle.domain.VehicleRepository
import com.mozgobolt.feature.vehicle.domain.VehicleService
import com.mozgobolt.feature.vehicle.service.VehicleServiceI
import io.ktor.server.application.Application
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.plugins.di.provide
import io.ktor.server.plugins.di.resolve

fun Application.configureVehicleDependencyInjection() {
    dependencies {
        provide<VehicleRepository> { VehicleRepositoryI() }
        provide<VehicleService> {
            VehicleServiceI(
                companyRepository = resolve(),
                vehicleRepository = resolve(),
                membershipRepository = resolve(),
                vehicleAssignmentService = resolve(),
                syncService = resolve(),
                imageSanitizer = resolve(),
                virusScanner = resolve(),
                imageStorage = resolve(),
                tx = resolve(),
                vehicleLocationHub = resolve(),
                mediaDeletionOutboxRepository = resolve(),
                allowedPictureHosts = resolve<AppConfig>().allowedPictureHosts(),
            )
        }
    }
}
