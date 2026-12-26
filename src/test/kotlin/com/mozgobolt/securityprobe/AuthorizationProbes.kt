/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.securityprobe

import com.mozgobolt.loadtest.forwardedFor
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.util.UUID

private const val HTTP_BAD_REQUEST = 400
private const val HTTP_FORBIDDEN = 403
private const val HTTP_NOT_FOUND = 404

private data class VendorFixture(
    val account: ProbeAccount,
    val companyId: Long,
    val vehicleId: Long,
)

/**
 * Checks that a role-gated endpoint rejects the wrong role (OWASP API5:2023, Broken Function Level
 * Authorization) and that a resource scoped to one tenant is invisible/unusable to another (API1,
 * Broken Object Level Authorization). Every expectation is what the OpenAPI doc and the handlers'
 * own documented error vocabulary (`VehicleError.NOT_A_MEMBER`, `SavedLocationError.NOT_FOUND`, ...)
 * already commit to, checked by calling the real endpoint — not derived from reading what a
 * particular code path currently happens to return.
 */
internal suspend fun authorizationProbes(
    api: ProbeApi,
    accounts: ProbeAccountFactory,
): List<ProbeOutcome> {
    val vendorA = accounts.vendorFixture(api, "Fleet Alpha")
    val vendorB = accounts.vendorFixture(api, "Fleet Bravo")
    val buyerA = accounts.register("BUYER")
    val buyerB = accounts.register("BUYER")
    val buyerASavedLocationId = api.createSavedLocation(buyerA.accessToken)
    val buyerAInstallationId = UUID.randomUUID().toString()
    val installationResponse =
        api.postJson(
            "/api/v1/device-installations",
            json =
                JsonObject(
                    mapOf(
                        "installationId" to JsonPrimitive(buyerAInstallationId),
                        "platform" to JsonPrimitive("ANDROID"),
                    ),
                ).toString(),
            accessToken = buyerA.accessToken,
        )
    val buyerAInstallationRecordId =
        checkNotNull(installationResponse.field("id")?.toString()?.toLongOrNull()) {
            "could not register probe device installation: " +
                "HTTP ${installationResponse.status} ${installationResponse.body}"
        }

    val fixture =
        AuthorizationFixture(
            vendorA = vendorA,
            vendorB = vendorB,
            buyerA = buyerA,
            buyerB = buyerB,
            buyerASavedLocationId = buyerASavedLocationId,
            buyerAInstallationId = buyerAInstallationId,
            buyerAInstallationRecordId = buyerAInstallationRecordId,
        )
    return functionLevelAndMembershipProbes(api, accounts, fixture) +
        objectLevelProbes(api, fixture) +
        propertyLevelProbes(api, fixture)
}

private data class AuthorizationFixture(
    val vendorA: VendorFixture,
    val vendorB: VendorFixture,
    val buyerA: ProbeAccount,
    val buyerB: ProbeAccount,
    val buyerASavedLocationId: Long,
    val buyerAInstallationId: String,
    val buyerAInstallationRecordId: Long,
)

private suspend fun functionLevelAndMembershipProbes(
    api: ProbeApi,
    accounts: ProbeAccountFactory,
    fixture: AuthorizationFixture,
): List<ProbeOutcome> {
    val vendorA = fixture.vendorA
    val buyerA = fixture.buyerA
    return listOf(
        functionLevelProbe(
            api,
            "a BUYER token cannot submit vendor telemetry",
            "/api/v1/vehicle-tracking/telemetry",
            buyerA,
            body = validTelemetryBody(),
        ),
        functionLevelProbe(
            api,
            "a VENDOR token cannot open the buyer live map",
            "/api/v1/vehicle-tracking/live?lat=0&lon=0",
            vendorA.account,
            get = true,
        ),
        functionLevelProbe(
            api,
            "a BUYER token cannot create a company (vendor-only)",
            "/api/v1/companies",
            buyerA,
            body =
                JsonObject(
                    mapOf("name" to JsonPrimitive("Should Be Rejected")),
                ).toString(),
        ),
        probe(
            ProbeCategory.BROKEN_FUNCTION_LEVEL_AUTHORIZATION,
            "a VENDOR token cannot ping a vehicle (ping is buyer-only)",
            "POST /vehicles/{id}/ping with a VENDOR token -> 403",
        ) {
            val response =
                api.postJson(
                    "/api/v1/vehicles/${vendorA.vehicleId}/ping",
                    json =
                        JsonObject(
                            mapOf("latitude" to JsonPrimitive(0.0), "longitude" to JsonPrimitive(0.0)),
                        ).toString(),
                    accessToken = vendorA.account.accessToken,
                )
            expectForbidden(response)
        },
        probe(
            ProbeCategory.BROKEN_FUNCTION_LEVEL_AUTHORIZATION,
            "a company member who is not its admin cannot read its invite code",
            "GET /companies/{id}/invite-code as a non-admin member -> 403 NOT_ADMIN",
        ) {
            val memberVendor = accounts.register("VENDOR")
            val code =
                api
                    .get(
                        "/api/v1/companies/${vendorA.companyId}/invite-code",
                        accessToken = vendorA.account.accessToken,
                    ).stringField("inviteCode")
            checkNotNull(code) { "could not read the admin's own invite code to join with" }
            val joined =
                api.postJson(
                    "/api/v1/companies/join",
                    JsonObject(mapOf("inviteCode" to JsonPrimitive(code))).toString(),
                    memberVendor.accessToken,
                    headers = mapOf("X-Forwarded-For" to forwardedFor(memberVendor.clientAddress)),
                )
            if (joined.status !=
                HttpStatusCode.OK.value
            ) {
                return@probe fail("the member fixture could not even join: HTTP ${joined.status} ${joined.body}")
            }

            val response =
                api.get(
                    "/api/v1/companies/${vendorA.companyId}/invite-code",
                    accessToken = memberVendor.accessToken,
                )
            if (response.status ==
                HTTP_FORBIDDEN
            ) {
                pass()
            } else {
                fail("expected 403, got HTTP ${response.status} ${response.body}")
            }
        },
    )
}

private suspend fun objectLevelProbes(
    api: ProbeApi,
    fixture: AuthorizationFixture,
): List<ProbeOutcome> = vendorObjectLevelProbes(api, fixture) + buyerObjectLevelProbes(api, fixture)

private suspend fun vendorObjectLevelProbes(
    api: ProbeApi,
    fixture: AuthorizationFixture,
): List<ProbeOutcome> {
    val vendorA = fixture.vendorA
    val vendorB = fixture.vendorB
    return listOf(
        probe(
            ProbeCategory.BROKEN_OBJECT_LEVEL_AUTHORIZATION,
            "a vendor cannot patch another company's vehicle",
            "PATCH /companies/{companyId}/vehicles/{id} for vendor B's vehicle, using vendor A's token and " +
                "vendor B's companyId -> rejected (vendor A is not a member of that company)",
        ) {
            val response =
                api.patchJson(
                    "/api/v1/companies/${vendorB.companyId}/vehicles/${vendorB.vehicleId}",
                    json = JsonObject(mapOf("licensePlate" to JsonPrimitive("HACKED-1"))).toString(),
                    accessToken = vendorA.account.accessToken,
                    headers = mapOf("If-Match" to "\"v1\""),
                )
            expectForbidden(response)
        },
        probe(
            ProbeCategory.BROKEN_OBJECT_LEVEL_AUTHORIZATION,
            "a vendor cannot archive another company's vehicle",
            "POST /companies/{companyId}/vehicles/{id}/archive for vendor B's vehicle, using vendor A's " +
                "token -> rejected",
        ) {
            val response =
                api.postJson(
                    "/api/v1/companies/${vendorB.companyId}/vehicles/${vendorA.vehicleId}/archive",
                    "{}",
                    vendorA.account.accessToken,
                )
            expectForbidden(response)
        },
        probe(
            ProbeCategory.BROKEN_OBJECT_LEVEL_AUTHORIZATION,
            "a vendor cannot list another company's members",
            "GET /companies/{id}/members for a company the caller never joined -> 403 NOT_A_MEMBER",
        ) {
            expectForbidden(
                api.get("/api/v1/companies/${vendorB.companyId}/members", accessToken = vendorA.account.accessToken),
            )
        },
        probe(
            ProbeCategory.BROKEN_OBJECT_LEVEL_AUTHORIZATION,
            "a vendor cannot read another company's details",
            "GET /companies/{id} for a company the caller never joined -> 403/404",
        ) {
            val response =
                api.get("/api/v1/companies/${vendorB.companyId}", accessToken = vendorA.account.accessToken)
            if (response.status == HTTP_FORBIDDEN || response.status == HTTP_NOT_FOUND) {
                pass()
            } else {
                fail("expected 403 or 404, got HTTP ${response.status} ${response.body}")
            }
        },
    )
}

private suspend fun buyerObjectLevelProbes(
    api: ProbeApi,
    fixture: AuthorizationFixture,
): List<ProbeOutcome> {
    val buyerA = fixture.buyerA
    val buyerB = fixture.buyerB
    val buyerASavedLocationId = fixture.buyerASavedLocationId
    val buyerAInstallationId = fixture.buyerAInstallationId
    val buyerAInstallationRecordId = fixture.buyerAInstallationRecordId
    return listOf(
        probe(
            ProbeCategory.BROKEN_OBJECT_LEVEL_AUTHORIZATION,
            "a buyer cannot delete another buyer's saved location",
            "DELETE /saved-locations/{id} for buyer A's saved location using buyer B's token -> 404 " +
                "(never a silent 204), and the location still belongs to buyer A afterward",
        ) {
            val deleteAsOther =
                api.delete(
                    "/api/v1/saved-locations/$buyerASavedLocationId",
                    accessToken = buyerB.accessToken,
                )
            if (deleteAsOther.status != HTTP_NOT_FOUND) {
                return@probe fail("expected 404, got HTTP ${deleteAsOther.status} ${deleteAsOther.body}")
            }
            val stillThere = api.get("/api/v1/saved-locations", accessToken = buyerA.accessToken).body
            if (buyerASavedLocationId.toString() in
                stillThere
            ) {
                pass()
            } else {
                fail("buyer A's saved location was gone after buyer B's delete attempt")
            }
        },
        probe(
            ProbeCategory.BROKEN_OBJECT_LEVEL_AUTHORIZATION,
            "a buyer cannot unregister another buyer's device installation by record id",
            "DELETE /device-installations/{id} for buyer A's installation id using buyer B's token -> 404",
        ) {
            val response =
                api.delete(
                    "/api/v1/device-installations/$buyerAInstallationRecordId",
                    accessToken = buyerB.accessToken,
                )
            if (response.status == HTTP_NOT_FOUND) {
                pass()
            } else {
                fail("expected 404, got HTTP ${response.status} ${response.body}")
            }
        },
        probe(
            ProbeCategory.BROKEN_OBJECT_LEVEL_AUTHORIZATION,
            "a buyer cannot unregister another buyer's device installation by token",
            "POST /device-installations/unregister for buyer A's installation token using buyer B's token -> 404",
        ) {
            val response =
                api.postJson(
                    "/api/v1/device-installations/unregister",
                    json =
                        JsonObject(
                            mapOf("installationId" to JsonPrimitive(buyerAInstallationId)),
                        ).toString(),
                    accessToken = buyerB.accessToken,
                )
            if (response.status == HTTP_NOT_FOUND) {
                pass()
            } else {
                fail("expected 404, got HTTP ${response.status} ${response.body}")
            }
        },
    )
}

private suspend fun propertyLevelProbes(
    api: ProbeApi,
    fixture: AuthorizationFixture,
): List<ProbeOutcome> =
    listOf(
        probe(
            ProbeCategory.BROKEN_OBJECT_PROPERTY_LEVEL_AUTHORIZATION,
            "mass-assignment of role/isEmailVerified/companyId in register and profile update is rejected",
            "POST /auth/register and PATCH /users/me/contact-info with extra role, isEmailVerified, " +
                "companyId fields -> 400 and buyer role remains unchanged",
        ) {
            val email = "bopla-probe-${UUID.randomUUID()}@loadtest.invalid"
            val secretPassphrase = "${UUID.randomUUID()}-${UUID.randomUUID()}"
            val registerBody =
                JsonObject(
                    mapOf(
                        "email" to JsonPrimitive(email),
                        "password" to JsonPrimitive(secretPassphrase),
                        "name" to JsonPrimitive("BOPLA Probe"),
                        "role" to JsonPrimitive("BUYER"),
                        "isAtLeast16" to JsonPrimitive(true),
                        "isEmailVerified" to JsonPrimitive(true),
                        "companyId" to JsonPrimitive(fixture.vendorA.companyId),
                    ),
                ).toString()
            val registerResponse =
                api.postJson(
                    "/api/v1/auth/register",
                    json = registerBody,
                    headers = mapOf("X-Forwarded-For" to forwardedFor(nextOneOffAuthClientAddress())),
                )
            if (registerResponse.status != HTTP_BAD_REQUEST) {
                return@probe fail("register with extra BOPLA fields returned HTTP ${registerResponse.status}")
            }

            val patchBody =
                JsonObject(
                    mapOf(
                        "phoneNumber" to JsonPrimitive("+36301234567"),
                        "role" to JsonPrimitive("VENDOR"),
                        "isEmailVerified" to JsonPrimitive(true),
                        "companyId" to JsonPrimitive(fixture.vendorA.companyId),
                    ),
                ).toString()
            val patchResponse =
                api.patchJson(
                    "/api/v1/users/me/contact-info",
                    json = patchBody,
                    accessToken = fixture.buyerA.accessToken,
                    headers = mapOf(HttpHeaders.IfMatch to "\"v1\""),
                )
            if (patchResponse.status != HTTP_BAD_REQUEST) {
                return@probe fail("contact-info PATCH with extra BOPLA fields returned HTTP ${patchResponse.status}")
            }

            val profile = api.get("/api/v1/auth/me", accessToken = fixture.buyerA.accessToken)
            val role = profile.stringField("role")
            if (role == "BUYER") pass() else fail("buyer role unexpectedly became '${role ?: "<null>"}'")
        },
    )

private suspend fun ProbeAccountFactory.vendorFixture(
    api: ProbeApi,
    companyName: String,
): VendorFixture {
    val account = register("VENDOR")
    val companyResponse =
        api.postJson(
            "/api/v1/companies",
            JsonObject(mapOf("name" to JsonPrimitive(companyName))).toString(),
            account.accessToken,
            headers = mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
        )
    val companyId = companyResponse.field("id")?.toString()?.toLongOrNull()
    checkNotNull(companyId) {
        "could not create a probe fixture company: HTTP ${companyResponse.status} ${companyResponse.body}"
    }

    val vehicleResponse =
        api.postJson(
            "/api/v1/companies/$companyId/vehicles",
            JsonObject(
                mapOf(
                    "label" to JsonPrimitive("Probe Vehicle"),
                    "licensePlate" to JsonPrimitive("PR-${account.userId}"),
                ),
            ).toString(),
            account.accessToken,
            headers = mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
        )
    val vehicleId = vehicleResponse.field("id")?.toString()?.toLongOrNull()
    checkNotNull(vehicleId) {
        "could not create a probe fixture vehicle: HTTP ${vehicleResponse.status} ${vehicleResponse.body}"
    }

    return VendorFixture(account, companyId, vehicleId)
}

private suspend fun ProbeApi.createSavedLocation(accessToken: String): Long {
    val body =
        JsonObject(
            mapOf(
                "label" to JsonPrimitive("Home"),
                "latitude" to JsonPrimitive(0.0),
                "longitude" to JsonPrimitive(0.0),
                "radiusKm" to JsonPrimitive(1.0),
            ),
        )
    val response =
        postJson(
            "/api/v1/saved-locations",
            body.toString(),
            accessToken,
            headers = mapOf("Idempotency-Key" to UUID.randomUUID().toString()),
        )
    return checkNotNull(response.field("id")?.toString()?.toLongOrNull()) {
        "could not create a probe fixture saved location: HTTP ${response.status} ${response.body}"
    }
}

private suspend fun functionLevelProbe(
    api: ProbeApi,
    name: String,
    path: String,
    account: ProbeAccount,
    get: Boolean = false,
    body: String = "{}",
): ProbeOutcome =
    probe(ProbeCategory.BROKEN_FUNCTION_LEVEL_AUTHORIZATION, name, "$path with the wrong role's token -> 403") {
        val response =
            if (get) {
                api.get(
                    path,
                    accessToken = account.accessToken,
                )
            } else {
                api.postJson(path, body, account.accessToken)
            }
        expectForbidden(response)
    }

private fun validTelemetryBody(): String =
    JsonObject(
        mapOf(
            "points" to
                JsonArray(
                    listOf(
                        JsonObject(
                            mapOf(
                                "latitude" to JsonPrimitive(0.0),
                                "longitude" to JsonPrimitive(0.0),
                                "recordedAt" to JsonPrimitive(Instant.now().toString()),
                            ),
                        ),
                    ),
                ),
        ),
    ).toString()

private fun expectForbidden(response: ProbeResponse): ProbeCheckResult =
    if (response.status ==
        HTTP_FORBIDDEN
    ) {
        pass()
    } else {
        fail("expected 403, got HTTP ${response.status} ${response.body}")
    }
