/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.deviceInstallation.routing.dto.request

import com.mozgobolt.feature.deviceInstallation.domain.model.DeviceInstallationConstraints
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertTrue

class UnregisterDeviceInstallationRequestDtoTest {
    @Test
    fun `a well-formed installation id has no validation errors`() {
        assertTrue(
            UnregisterDeviceInstallationRequestDto(installationId = UUID.randomUUID().toString())
                .validate()
                .isEmpty(),
        )
    }

    @Test
    fun `a blank installation id is rejected`() {
        listOf("", "   ").forEach { blank ->
            assertTrue(
                UnregisterDeviceInstallationRequestDto(installationId = blank).validate().isNotEmpty(),
            )
        }
    }

    @Test
    fun `control characters in an installation id are rejected`() {
        val base = UUID.randomUUID().toString()
        listOf("$base\u0000suffix", "$base\u001Bsuffix").forEach { installationId ->
            assertTrue(
                UnregisterDeviceInstallationRequestDto(installationId = installationId)
                    .validate()
                    .isNotEmpty(),
            )
        }
    }

    @Test
    fun `an installation id over the max length is rejected`() {
        val tooLong = "a".repeat(DeviceInstallationConstraints.INSTALLATION_ID_MAX_LENGTH + 1)
        assertTrue(
            UnregisterDeviceInstallationRequestDto(installationId = tooLong).validate().isNotEmpty(),
        )
    }

    @Test
    fun `an installation id at exactly the max length is accepted`() {
        val exactLength = "a".repeat(DeviceInstallationConstraints.INSTALLATION_ID_MAX_LENGTH)
        assertTrue(
            UnregisterDeviceInstallationRequestDto(installationId = exactLength).validate().isEmpty(),
        )
    }
}
