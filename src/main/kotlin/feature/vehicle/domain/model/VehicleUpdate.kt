/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.domain.model

import com.mozgobolt.core.domain.patch.PatchField

data class VehicleUpdate(
    val licensePlate: PatchField<String> = PatchField.Omitted,
    val pictureUrl: PatchField<String> = PatchField.Omitted,
)
