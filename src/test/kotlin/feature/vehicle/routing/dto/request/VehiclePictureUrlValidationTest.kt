/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.vehicle.routing.dto.request

import com.mozgobolt.core.domain.patch.PatchField
import kotlin.test.Test
import kotlin.test.assertTrue

class VehiclePictureUrlValidationTest {
    @Test
    fun `create and update DTOs accept null or valid public https pictureUrl`() {
        assertTrue(CreateVehicleRequestDto("Truck", "ABC-123", null).validate().isEmpty())
        assertTrue(UpdateVehicleRequestDto(PatchField.Value("ABC-123"), PatchField.Null).validate().isEmpty())
        assertTrue(UpdateVehicleRequestDto(PatchField.Value("ABC-123"), PatchField.Omitted).validate().isEmpty())

        val validUrls =
            listOf(
                "https://cdn.example.com/v1.jpg",
                "https://cdn.example.com:443/v1.jpg",
                "https://cdn.example.com/v1.jpg?width=800&fmt=webp",
                "https://cdn.xn--p1ai/v1.jpg",
                "https://cdn.xn--wgbh1c/v1.jpg",
                "https://example.xn--wgbh1c/v1.jpg",
                "HTTPS://CDN.Example.Com/v1.jpg",
            )

        for (url in validUrls) {
            assertTrue(
                CreateVehicleRequestDto("Truck", "ABC-123", url).validate().isEmpty(),
                "Expected CreateVehicleRequestDto to accept $url",
            )
            assertTrue(
                UpdateVehicleRequestDto(PatchField.Value("ABC-123"), PatchField.Value(url)).validate().isEmpty(),
                "Expected UpdateVehicleRequestDto to accept $url",
            )
        }
    }

    @Test
    fun `create and update DTOs reject non-https, malformed, userinfo, port, fragment, and control pictureUrl`() {
        val overlongUrl = "https://cdn.example.com/" + "a".repeat(500)
        val invalidUrls =
            listOf(
                "javascript:alert(1)",
                "data:image/svg+xml,<svg/>",
                "http://cdn.example.com/v1.jpg",
                "   ",
                overlongUrl,
                "https://user:pass@cdn.example.com/a.jpg",
                "https://user@cdn.example.com/a.jpg",
                "https://@cdn.example.com/a.jpg",
                "https://cdn.example.com:8443/a.jpg",
                "https://cdn.example.com:80/a.jpg",
                "https://cdn.example.com:/v1.jpg",
                "https://cdn.example.com:0443/v1.jpg",
                "https://cdn.example.com/a.jpg#frag",
                "https://cdn.example.com/a.jpg#",
                "https://cdn.example.com\\a.jpg",
                "https://cdn.example.com/a\\b.jpg",
                "https://cdn.example.com/a b.jpg",
                "https://cdn.example.com/a\nb.jpg",
                "https://cdn.example.com/a\u0000b.jpg",
                "https://cdn.example.com/a\u00A0b.jpg",
                "https://cdn.example.com/a\u200Bb.jpg",
                "https://cdn.example.com/a\u200Cb.jpg",
                "https://cdn.example.com/a\u200Db.jpg",
                "https://cdn.example.com/a\u2060b.jpg",
                "https://cdn.example.com/a\uFEFFb.jpg",
                "https://cdn.example.com/a\u00ADb.jpg",
                "https://cdn.example.com/a\u180Eb.jpg",
                "https://cdn.example.com/a\uDB40\uDC20b.jpg",
                "https://cdn.example.com/a\uD800b.jpg",
                "https://cdn.example.com/a\u202Eb.jpg",
                "https://cdn.example.com/a\u2066b.jpg",
                "https://cdn.example.com/a\u200Fb.jpg",
            )

        assertAllRejected(invalidUrls)
    }

    @Test
    fun `create and update DTOs reject IP literals, internal hosts, and invalid DNS labels in pictureUrl`() {
        val overlongLabelHost = "https://" + "a".repeat(64) + ".example.com/a.jpg"
        val invalidHosts =
            listOf(
                "https://127.0.0.1/a.jpg",
                "https://169.254.169.254/latest/meta-data/",
                "https://10.0.0.1/a.jpg",
                "https://192.168.1.1/a.jpg",
                "https://100.64.0.1/a.jpg",
                "https://[::1]/a.jpg",
                "https://[fc00::1]/a.jpg",
                "https://2130706433/a.jpg",
                "https://0x7f000001/a.jpg",
                "https://0177.0.0.1/a.jpg",
                "https://localhost/a.jpg",
                "https://redis/a.jpg",
                "https://app.local/a.jpg",
                "https://metadata.google.internal/a.jpg",
                "https://foo.localhost/a.jpg",
                "https://host.home.arpa/a.jpg",
                "https://service.localdomain/a.jpg",
                "https://app.lan/a.jpg",
                "https://int.corp/a.jpg",
                "https://portal.intranet/a.jpg",
                "https://1.168.192.in-addr.arpa/a.jpg",
                "https://metadata.goog/computeMetadata/v1/",
                "https://hidden.onion/a.jpg",
                "https://host.invalid/a.jpg",
                "https://name.alt/a.jpg",
                "https://nas.home/a.jpg",
                "https://app.private/a.jpg",
                "https://cdn.xn--00/v1.jpg",
                "https://cdn.xn--a--b/v1.jpg",
                "https://xn--00.example.com/v1.jpg",
                "https://cdn.example.com./a.jpg",
                "https://-cdn.example.com/a.jpg",
                "https://cdn-.example.com/a.jpg",
                overlongLabelHost,
            )

        assertAllRejected(invalidHosts)
    }

    @Test
    fun `update DTO accepts own vehicle picture route syntax while create DTO rejects it`() {
        val selfRoute = "/api/v1/vehicles/42/picture"
        assertTrue(CreateVehicleRequestDto("Truck", "ABC-123", selfRoute).validate().isNotEmpty())
        assertTrue(UpdateVehicleRequestDto(PatchField.Omitted, PatchField.Value(selfRoute)).validate().isEmpty())
    }

    private fun assertAllRejected(invalidUrls: List<String>) {
        for (url in invalidUrls) {
            assertTrue(
                CreateVehicleRequestDto("Truck", "ABC-123", url).validate().isNotEmpty(),
                "Expected CreateVehicleRequestDto to reject $url",
            )
            assertTrue(
                UpdateVehicleRequestDto(PatchField.Value("ABC-123"), PatchField.Value(url)).validate().isNotEmpty(),
                "Expected UpdateVehicleRequestDto to reject $url",
            )
        }
    }
}
