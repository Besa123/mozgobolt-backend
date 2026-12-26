/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.domain

import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.domain.pagination.DEFAULT_MAX_PAGE_SIZE
import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.feature.company.domain.model.CompanyRole
import com.mozgobolt.feature.vehicle.domain.model.CompanyVehiclesPage
import com.mozgobolt.feature.vehicle.domain.model.Vehicle
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehiclePicture
import com.mozgobolt.feature.vehicle.domain.model.VehiclePictureResult
import com.mozgobolt.feature.vehicle.domain.model.VehicleUpdate
import java.nio.file.Path

/** Vehicle-management use cases with company authorization enforced by the service layer. */
interface VehicleService {
    /** Creates a vehicle for a company managed by the caller. */
    suspend fun createVehicle(
        adminUserId: Long,
        companyId: Long,
        label: String,
        licensePlate: String,
        pictureUrl: String? = null,
    ): AppResult<Vehicle, VehicleError>

    /** Verifies that [adminUserId] currently holds administrative access to [companyId]. */
    suspend fun verifyAdminAccess(
        adminUserId: Long,
        companyId: Long,
    ): AppResult<Unit, VehicleError> = AppResult.Success(Unit)

    /**
     * Fast read-only check verifying [adminUserId] can upload a picture for active [vehicleId] in
     * [companyId] (and matches [expectedVersion] when supplied), executed before buffering
     * multipart upload data to temporary disk.
     */
    suspend fun canUploadPicture(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        expectedVersion: Long? = null,
    ): VehicleError? = null

    /** Updates a vehicle's details and picture URL when its version matches [expectedVersion]. */
    suspend fun updateVehicle(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        update: VehicleUpdate,
        expectedVersion: Long,
    ): AppResult<Vehicle, VehicleError>

    /** Lists a keyset-paginated slice of vehicles belonging to a company visible to the caller. */
    suspend fun listCompanyVehicles(
        userId: Long,
        companyId: Long,
        maxPageSize: Int = DEFAULT_MAX_PAGE_SIZE,
        cursor: IdKeysetCursor? = null,
    ): AppResult<PageResult<Vehicle>, VehicleError>

    /** Lists a keyset-paginated slice of company vehicles alongside the caller's [CompanyRole]. */
    suspend fun listCompanyVehiclesWithRole(
        userId: Long,
        companyId: Long,
        maxPageSize: Int = DEFAULT_MAX_PAGE_SIZE,
        cursor: IdKeysetCursor? = null,
    ): AppResult<CompanyVehiclesPage, VehicleError> =
        listCompanyVehicles(userId, companyId, maxPageSize, cursor).map { page ->
            CompanyVehiclesPage(vehicles = page, callerRole = CompanyRole.ADMIN)
        }

    /** Returns the caller's role in [companyId], or `null` when not a member. */
    suspend fun findCallerCompanyRole(
        userId: Long,
        companyId: Long,
    ): CompanyRole? = CompanyRole.ADMIN

    /**
     * Unlike [listCompanyVehicles], deliberately not membership-gated — any authenticated user
     * (buyer or vendor) can look up a vehicle they see on the public live map, not just this
     * company's own members. An archived vehicle is treated as not found, same as one belonging
     * to a different company.
     */
    suspend fun findVehicle(vehicleId: Long): AppResult<Vehicle, VehicleError>

    /**
     * Viewer-scoped lookup strictly restricted to same-company members; non-members and buyers
     * receive [VehicleError.VEHICLE_NOT_FOUND].
     */
    suspend fun findVehicleForViewer(
        viewerUserId: Long,
        vehicleId: Long,
    ): AppResult<Vehicle, VehicleError> = findVehicle(vehicleId)

    /**
     * Soft-deletes (archives) a vehicle rather than removing its row — its driving history
     * survives, governed by the existing 30-day `vehicle_locations` retention window, not by this
     * action. Force-ends whatever active assignment the vehicle has, if any, through the proper
     * path (so the live map is cleared too). Archiving an already-archived vehicle is a clean
     * no-op success, not an error.
     */
    suspend fun archiveVehicle(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
    ): AppResult<Unit, VehicleError>

    /**
     * Scans, sanitizes (re-encodes to a bounded-size JPEG), and stores [file] under a
     * versioned private key. The active key is committed with [Vehicle.pictureUrl] (optionally
     * guarded by [expectedVersion]) so failed or concurrent uploads cannot overwrite the currently
     * served image. Old objects are enqueued to the deletion outbox in the same transaction.
     */
    suspend fun uploadVehiclePicture(
        adminUserId: Long,
        companyId: Long,
        vehicleId: Long,
        file: Path,
        expectedVersion: Long? = null,
    ): AppResult<Vehicle, VehicleError>

    /** Viewer-scoped picture lookup matching [findVehicleForViewer] visibility rules. */
    suspend fun getVehiclePictureForViewer(
        viewerUserId: Long,
        vehicleId: Long,
    ): AppResult<VehiclePicture, VehicleError>

    /**
     * Viewer-scoped conditional picture lookup that evaluates [isNotModified] against the
     * vehicle's current version before reading bytes from object storage.
     */
    suspend fun getVehiclePictureForViewer(
        viewerUserId: Long,
        vehicleId: Long,
        isNotModified: (Long) -> Boolean,
    ): AppResult<VehiclePictureResult, VehicleError> =
        getVehiclePictureForViewer(viewerUserId, vehicleId).map { picture ->
            if (isNotModified(picture.version)) {
                VehiclePictureResult.NotModified(picture.version)
            } else {
                VehiclePictureResult.Content(picture)
            }
        }
}
