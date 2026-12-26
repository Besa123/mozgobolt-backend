/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.domain

import com.mozgobolt.core.domain.pagination.IdKeysetCursor
import com.mozgobolt.core.domain.pagination.PageResult
import com.mozgobolt.feature.vehicle.domain.model.UpdateVehiclePictureWithConsent
import com.mozgobolt.feature.vehicle.domain.model.Vehicle

/** Erasure port for clearing user photo-consent attestations on account deletion. */
interface VehiclePhotoConsentEraser {
    /**
     * Clears `photoConsentAttestedByUserId` (`null`) on all vehicles where it matches [userId],
     * leaving `photoConsentAttestedAt` and `version` untouched. Returns the number of updated rows.
     */
    suspend fun clearPhotoConsentAttestedBy(userId: Long): Int
}

/** Persistence operations for vehicle records and their archival state. */
interface VehicleRepository : VehiclePhotoConsentEraser {
    /**
     * `null` means a concurrent request already took this exact (companyId, licensePlate) pair
     * first — the DB's `UNIQUE(company_id, license_plate)` index is the actual guard, mirroring
     * [com.mozgobolt.feature.company.domain.CompanyMembershipRepository.addIfAbsent]'s contract.
     * The caller turns that into [com.mozgobolt.feature.vehicle.domain.model.VehicleError.LICENSE_PLATE_TAKEN]
     * rather than letting a raw constraint violation surface.
     */
    suspend fun create(
        companyId: Long,
        label: String,
        licensePlate: String,
        pictureUrl: String? = null,
    ): Vehicle?

    /** Finds a vehicle by its identifier. */
    suspend fun findById(vehicleId: Long): Vehicle?

    /** Finds the company IDs for a bounded set of existing vehicles. */
    suspend fun findCompanyIdsByVehicleIds(vehicleIds: Set<Long>): Map<Long, Long> {
        val companyIdsByVehicleId = mutableMapOf<Long, Long>()
        for (vehicleId in vehicleIds) {
            findById(vehicleId)?.let { vehicle -> companyIdsByVehicleId[vehicleId] = vehicle.companyId }
        }
        return companyIdsByVehicleId
    }

    /**
     * Reads a fresh vehicle snapshot while locking its row for the caller's transaction.
     * Use after locking the owning company row when a vehicle state change must serialize with
     * company membership, assignment, or deletion operations.
     */
    suspend fun findByIdForUpdate(vehicleId: Long): Vehicle?

    /** Lists active vehicles associated with a company. */
    suspend fun findAllByCompany(companyId: Long): List<Vehicle>

    /** Lists a keyset-paginated slice of active vehicles in [companyId] ordered by `id` ascending. */
    suspend fun findPageByCompany(
        companyId: Long,
        limit: Int,
        cursor: IdKeysetCursor? = null,
    ): PageResult<Vehicle>

    /**
     * Lists every vehicle ID owned by a company, including archived vehicles, in ascending order.
     * Use while the company row is locked when planning a cascade deletion.
     */
    suspend fun findAllIdsByCompany(companyId: Long): List<Long>

    /**
     * Lists all non-null picture storage keys for vehicles owned by [companyId], including archived
     * vehicles, so company deletion can clean up stored image objects post-commit.
     */
    suspend fun findAllPictureStorageKeysByCompany(companyId: Long): List<String> = emptyList()

    /** Finds a vehicle by its company and license plate. */
    suspend fun findByCompanyAndPlate(
        companyId: Long,
        licensePlate: String,
    ): Vehicle?

    /**
     * Atomically updates an active vehicle in [companyId] when its version matches
     * [expectedVersion], returning `null` if the vehicle is missing, archived, or stale. Does not
     * check plate uniqueness — the caller is expected to have already checked via
     * [findByCompanyAndPlate] inside the same transaction.
     */
    suspend fun updateDetails(
        vehicleId: Long,
        companyId: Long,
        licensePlate: String,
        pictureUrl: String?,
        pictureStorageKey: String? = null,
        expectedVersion: Long,
    ): Vehicle?

    /**
     * Sets `archivedAt` to now, but only if it isn't already set — a conditional `UPDATE`, so
     * re-archiving an already-archived vehicle is a safe no-op that never overwrites the original
     * archive instant. Returns `false` if [vehicleId] doesn't exist or was already archived; the
     * caller (which already loaded the vehicle to check this) treats either as "nothing left to
     * do," not an error.
     */
    suspend fun archive(vehicleId: Long): Boolean

    /**
     * `null` if [vehicleId] doesn't exist or [expectedVersion] (when supplied) does not match —
     * mirrors [updateDetails]'s contract, scoped to just the picture.
     */
    suspend fun updatePictureUrl(
        vehicleId: Long,
        pictureUrl: String?,
        pictureStorageKey: String? = null,
        expectedVersion: Long? = null,
    ): Vehicle?

    /**
     * Updates the uploaded vehicle picture along with the Ptk. § 2:48 consent attestation metadata
     * when [UpdateVehiclePictureWithConsent.expectedVersion] (if supplied) matches.
     */
    suspend fun updatePictureWithConsent(update: UpdateVehiclePictureWithConsent): Vehicle? =
        updatePictureUrl(
            vehicleId = update.vehicleId,
            pictureUrl = update.pictureUrl,
            pictureStorageKey = update.pictureStorageKey,
            expectedVersion = update.expectedVersion,
        )
}
