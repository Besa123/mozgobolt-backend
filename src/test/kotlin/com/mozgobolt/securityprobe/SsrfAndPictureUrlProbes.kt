/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.securityprobe

import io.ktor.http.HttpHeaders
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

private const val HTTP_BAD_REQUEST = 400
private const val THIRD_PARTY_PICTURE_URL = "https://evil.example/pic.jpg"

private val SSRF_PICTURE_URLS =
    listOf(
        "https://169.254.169.254/latest/meta-data/",
        "https://127.0.0.1/a.jpg",
        "https://[::1]/a.jpg",
        "https://cdn.example.com@127.0.0.1/a.jpg",
        "file:///etc/passwd",
    )

/**
 * Checks SSRF / untrusted `pictureUrl` rejection on vehicle creation and update
 * (OWASP API7:2023, Server-Side Request Forgery).
 */
internal suspend fun ssrfAndPictureUrlProbes(
    api: ProbeApi,
    accounts: ProbeAccountFactory,
): List<ProbeOutcome> {
    val vendor = accounts.createVendorWithVehicle(api, "SSRF Probe Fleet")
    return listOf(
        probe(
            ProbeCategory.SERVER_SIDE_REQUEST_FORGERY,
            "API7-01: arbitrary third-party pictureUrl is rejected on vehicle POST and PATCH",
            "POST /companies/{id}/vehicles and PATCH /companies/{companyId}/vehicles/{id} with " +
                "$THIRD_PARTY_PICTURE_URL -> 400",
        ) {
            val failures =
                rejectPictureUrlFailures(
                    api = api,
                    vendor = vendor,
                    pictureUrl = THIRD_PARTY_PICTURE_URL,
                )
            if (failures.isEmpty()) pass() else fail(failures.joinToString("; "))
        },
        probe(
            ProbeCategory.SERVER_SIDE_REQUEST_FORGERY,
            "API7-02: cloud metadata, loopback, IPv6, userinfo-spoof, and file:// pictureUrls are rejected",
            "all SSRF-shaped pictureUrl payloads on vehicle POST and PATCH -> 400",
        ) {
            val failures =
                SSRF_PICTURE_URLS.flatMap { url ->
                    rejectPictureUrlFailures(api = api, vendor = vendor, pictureUrl = url)
                }
            if (failures.isEmpty()) pass() else fail(failures.joinToString("; "))
        },
    )
}

private suspend fun rejectPictureUrlFailures(
    api: ProbeApi,
    vendor: VendorVehicleFixture,
    pictureUrl: String,
): List<String> {
    val failures = mutableListOf<String>()
    val postResponse =
        api.postJson(
            "/api/v1/companies/${vendor.companyId}/vehicles",
            json =
                JsonObject(
                    mapOf(
                        "label" to JsonPrimitive("Probe Truck"),
                        "licensePlate" to JsonPrimitive("SSRF-${UUID.randomUUID().toString().take(6)}"),
                        "pictureUrl" to JsonPrimitive(pictureUrl),
                    ),
                ).toString(),
            accessToken = vendor.account.accessToken,
            headers = mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
        )
    if (postResponse.status != HTTP_BAD_REQUEST) {
        failures += "POST $pictureUrl returned HTTP ${postResponse.status} ${postResponse.body.take(160)}"
    }

    val patchResponse =
        api.patchJson(
            "/api/v1/companies/${vendor.companyId}/vehicles/${vendor.vehicleId}",
            json = JsonObject(mapOf("pictureUrl" to JsonPrimitive(pictureUrl))).toString(),
            accessToken = vendor.account.accessToken,
            headers = mapOf(HttpHeaders.IfMatch to "\"v1\""),
        )
    if (patchResponse.status != HTTP_BAD_REQUEST) {
        failures += "PATCH $pictureUrl returned HTTP ${patchResponse.status} ${patchResponse.body.take(160)}"
    }
    return failures
}
