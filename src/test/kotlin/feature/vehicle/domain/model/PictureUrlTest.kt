/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.domain.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PictureUrlTest {
    @Test
    fun `parseExternal accepts only allowlisted HTTPS hosts and rejects third-party hosts and self-routes`() {
        val allowed = setOf("cdn.example.com", "media.example.org")

        assertEquals(
            "https://cdn.example.com/vehicles/1.jpg",
            PictureUrl.parseExternal("https://cdn.example.com/vehicles/1.jpg", allowed)?.value,
        )
        assertEquals(
            "https://MEDIA.Example.Org/vehicles/1.jpg",
            PictureUrl.parseExternal("https://MEDIA.Example.Org/vehicles/1.jpg", allowed)?.value,
        )

        assertNull(PictureUrl.parseExternal("https://evil.example.net/vehicles/1.jpg", allowed))
        assertNull(PictureUrl.parseExternal("https://cdn.example.com/vehicles/1.jpg", emptySet()))
        assertNull(PictureUrl.parseExternal("/api/v1/vehicles/1/picture", allowed))
    }

    @Test
    fun `parseForVehicle accepts own picture route or allowlisted HTTPS host and rejects foreign routes`() {
        val allowed = setOf("cdn.example.com")

        assertEquals(
            "/api/v1/vehicles/42/picture",
            PictureUrl.parseForVehicle("/api/v1/vehicles/42/picture", vehicleId = 42L, allowed)?.value,
        )
        assertEquals(
            "https://cdn.example.com/truck.jpg",
            PictureUrl.parseForVehicle("https://cdn.example.com/truck.jpg", vehicleId = 42L, allowed)?.value,
        )

        assertNull(PictureUrl.parseForVehicle("/api/v1/vehicles/99/picture", vehicleId = 42L, allowed))
        assertNull(PictureUrl.parseForVehicle("https://thirdparty.example.com/truck.jpg", vehicleId = 42L, allowed))
        assertNotNull(
            PictureUrl.validateAllowlistIssue("https://thirdparty.example.com/truck.jpg", allowed, vehicleId = 42L),
        )
        assertNull(PictureUrl.validateAllowlistIssue("/api/v1/vehicles/42/picture", emptySet(), vehicleId = 42L))
    }

    @Test
    fun `parseExternal rejects userinfo, suffix spoof, bad ports, trailing dot, IPs, punycode, and control chars`() {
        val allowed = setOf("cdn.example.com")
        val maliciousVectors =
            listOf(
                "https://user@cdn.example.com/a.jpg",
                "https://user:secret@cdn.example.com/a.jpg",
                "https://evil-cdn.example.com/a.jpg",
                "https://cdn.example.com:8443/a.jpg",
                "https://cdn.example.com./a.jpg",
                "https://127.0.0.1/a.jpg",
                "https://[::1]/a.jpg",
                "https://xn--00.example.com/a.jpg",
                "https://cdn.example.com/a\\b.jpg",
                "https://cdn.example.com/a b.jpg",
            )

        maliciousVectors.forEach { raw ->
            assertNull(PictureUrl.parseExternal(raw, allowed), "Expected PictureUrl to reject $raw")
            assertNotNull(
                PictureUrl.validateAllowlistIssue(raw, allowed),
                "Expected validateAllowlistIssue to reject $raw",
            )
        }
    }
}
