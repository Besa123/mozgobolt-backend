/*
 * SPDX-License-Identifier: Apache-2.0
 */

@file:Suppress("UnusedImports") // Detekt K1 misses Ktor's reified ApplicationCall.respond extension.

package com.mozgobolt.feature.vehicle.routing

import com.mozgobolt.core.modules.plugin.UPLOAD_BYTES_LIMIT
import com.mozgobolt.core.modules.plugin.UPLOAD_KIB_MAX_PER_WINDOW
import com.mozgobolt.core.modules.plugin.UPLOAD_KIB_WINDOW
import com.mozgobolt.core.modules.plugin.WeightedRateLimitPolicy
import com.mozgobolt.core.modules.plugin.bytesToRateLimitKib
import com.mozgobolt.core.modules.plugin.consumeWeightedRateLimit
import com.mozgobolt.core.modules.plugin.readFileSizeBytes
import com.mozgobolt.core.routing.IfMatchParseResult
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.routing.matchesIfNoneMatch
import com.mozgobolt.core.routing.parseIfMatchVersion
import com.mozgobolt.core.routing.respondNotModifiedWithEtag
import com.mozgobolt.core.routing.setVersionEtag
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.requirePositiveLongParam
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.vehicle.domain.LiveVehicleQueryService
import com.mozgobolt.feature.vehicle.domain.VehicleService
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehiclePictureResult
import com.mozgobolt.feature.vehicle.routing.dto.response.VehicleResponseDto
import com.mozgobolt.feature.vehicle.routing.dto.response.toResponseDto
import com.mozgobolt.feature.vehicleTracking.domain.LiveVehicleAliasCodec
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.RoutingContext
import java.nio.file.Path

private const val INVALID_COMPANY_ID = "INVALID_COMPANY_ID"
private const val INVALID_VEHICLE_ID = "INVALID_VEHICLE_ID"
private const val INVALID_IF_MATCH_CODE = "INVALID_IF_MATCH"
private const val INVALID_IF_MATCH_DETAIL = "If-Match must supply a strong quoted version ETag"
private const val PHOTO_CONSENT_ATTESTED_HEADER = "X-Photo-Consent-Attested"
private const val PHOTO_CONSENT_ATTESTATION_REQUIRED_CODE = "PHOTO_CONSENT_ATTESTATION_REQUIRED"
private const val PHOTO_CONSENT_ATTESTATION_REQUIRED_DETAIL =
    "Header X-Photo-Consent-Attested: true is required under Ptk. § 2:48 before uploading a vehicle photo"
private const val CORP_HEADER = "Cross-Origin-Resource-Policy"
private const val CORP_CROSS_ORIGIN = "cross-origin"
private const val PARAM_COMPANY_ID = "companyId"
internal val LIVE_VEHICLE_ALIAS_PATTERN = Regex("^[0-9a-f]{16}$")
private val UPLOAD_BYTE_BUDGET =
    WeightedRateLimitPolicy(
        bucket = UPLOAD_BYTES_LIMIT,
        limit = UPLOAD_KIB_MAX_PER_WINDOW,
        window = UPLOAD_KIB_WINDOW,
    )

private data class UploadPictureContext(
    val userId: Long,
    val companyId: Long,
    val vehicleId: Long,
    val expectedVersion: Long?,
)

private suspend fun RoutingContext.parseUploadPictureContext(): UploadPictureContext? {
    val userId = call.currentUserIdOrNull()
    if (userId == null) {
        call.respondUnauthorized()
        return null
    }
    val companyId = call.requirePositiveLongParam(PARAM_COMPANY_ID, INVALID_COMPANY_ID)
    val vehicleId = companyId?.let { call.requirePositiveLongParam("id", INVALID_VEHICLE_ID) }
    val hasValidParams = companyId != null && vehicleId != null
    if (!hasValidParams || !requirePhotoConsentAttestation(call)) return null
    return when (val parsed = parseIfMatchVersion(call.request.headers.getAll(HttpHeaders.IfMatch))) {
        IfMatchParseResult.Missing -> {
            UploadPictureContext(userId = userId, companyId = companyId, vehicleId = vehicleId, expectedVersion = null)
        }

        is IfMatchParseResult.Matched -> {
            UploadPictureContext(
                userId = userId,
                companyId = companyId,
                vehicleId = vehicleId,
                expectedVersion = parsed.expectedVersion,
            )
        }

        IfMatchParseResult.Invalid -> {
            respondInvalidIfMatch(call)
            null
        }
    }
}

private fun ApplicationCall.declaredLengthKib(): Int {
    val declaredLength = request.contentLength()
    return if (declaredLength != null && declaredLength > 0L) {
        bytesToRateLimitKib(declaredLength)
    } else {
        1
    }
}

internal suspend fun RoutingContext.preCheckUploadVehiclePicture(vehicleService: VehicleService): Boolean {
    val ctx = parseUploadPictureContext() ?: return false
    val precheckError =
        vehicleService.canUploadPicture(
            adminUserId = ctx.userId,
            companyId = ctx.companyId,
            vehicleId = ctx.vehicleId,
            expectedVersion = ctx.expectedVersion,
        )
    if (precheckError != null) {
        respondVehicleError(call, precheckError)
        return false
    }
    return consumeWeightedRateLimit(
        call = call,
        policy = UPLOAD_BYTE_BUDGET,
        weight = call.declaredLengthKib(),
    )
}

internal suspend fun RoutingContext.handleUploadVehiclePicture(
    vehicleService: VehicleService,
    file: Path,
) {
    val ctx = parseUploadPictureContext() ?: return
    val remainingKib = bytesToRateLimitKib(readFileSizeBytes(file)) - call.declaredLengthKib()
    if (
        remainingKib > 0 &&
        !consumeWeightedRateLimit(call = call, policy = UPLOAD_BYTE_BUDGET, weight = remainingKib)
    ) {
        return
    }

    val uploadResult =
        vehicleService.uploadVehiclePicture(
            adminUserId = ctx.userId,
            companyId = ctx.companyId,
            vehicleId = ctx.vehicleId,
            file = file,
            expectedVersion = ctx.expectedVersion,
        )
    uploadResult.fold(
        onSuccess = { vehicle ->
            call.setVersionEtag(vehicle.version)
            call.respond<VehicleResponseDto>(HttpStatusCode.OK, vehicle.toResponseDto())
        },
        onError = { error -> respondVehicleError(call, error) },
    )
}

internal suspend fun RoutingContext.handleGetVehiclePicture(vehicleService: VehicleService) {
    val userId = call.currentUserIdOrNull() ?: return call.respondUnauthorized()
    val vehicleId = call.requirePositiveLongParam("id", INVALID_VEHICLE_ID) ?: return

    val pictureResult =
        vehicleService.getVehiclePictureForViewer(
            viewerUserId = userId,
            vehicleId = vehicleId,
            isNotModified = { version -> call.matchesIfNoneMatch(version) },
        )
    respondVehiclePictureResult(pictureResult, fileName = "vehicle-$vehicleId.jpg")
}

internal suspend fun RoutingContext.handleGetLiveVehiclePicture(
    liveVehicleQueryService: LiveVehicleQueryService,
    liveVehicleAliasCodec: LiveVehicleAliasCodec,
) {
    call.currentUserIdOrNull() ?: return call.respondUnauthorized()
    val alias = call.parameters["vehicleAlias"]?.trim().orEmpty()
    if (!LIVE_VEHICLE_ALIAS_PATTERN.matches(alias)) {
        return respondVehicleError(call, VehicleError.VEHICLE_NOT_FOUND)
    }

    val pictureResult =
        liveVehicleQueryService.getLiveVehiclePictureByAlias(
            alias = alias,
            codec = liveVehicleAliasCodec,
            isNotModified = { version -> call.matchesIfNoneMatch(version) },
        )
    respondVehiclePictureResult(pictureResult, fileName = "live-vehicle-$alias.jpg")
}

private suspend fun RoutingContext.respondVehiclePictureResult(
    pictureResult: com.mozgobolt.core.domain.AppResult<VehiclePictureResult, VehicleError>,
    fileName: String,
) {
    pictureResult.fold(
        onSuccess = { result ->
            call.response.header(HttpHeaders.CacheControl, "private, no-cache")
            // Relies on explicit Bearer-header auth; re-evaluate if cookie auth is ever introduced.
            call.response.header(CORP_HEADER, CORP_CROSS_ORIGIN)
            when (result) {
                is VehiclePictureResult.NotModified -> {
                    call.respondNotModifiedWithEtag(result.version)
                }

                is VehiclePictureResult.Content -> {
                    call.setVersionEtag(result.picture.version)
                    call.response.header(
                        HttpHeaders.ContentDisposition,
                        ContentDisposition.Attachment
                            .withParameter(ContentDisposition.Parameters.FileName, fileName)
                            .toString(),
                    )
                    call.respondBytes(result.picture.bytes, ContentType.Image.JPEG)
                }
            }
        },
        onError = { error -> respondVehicleError(call, error) },
    )
}

private suspend fun requirePhotoConsentAttestation(call: ApplicationCall): Boolean {
    val values = call.request.headers.getAll(PHOTO_CONSENT_ATTESTED_HEADER)
    if (values?.run { singleOrNull()?.trim() } == "true") {
        return true
    }
    call.respondProblem(
        status = HttpStatusCode.BadRequest,
        code = PHOTO_CONSENT_ATTESTATION_REQUIRED_CODE,
        detail = PHOTO_CONSENT_ATTESTATION_REQUIRED_DETAIL,
    )
    return false
}

private suspend fun respondInvalidIfMatch(call: ApplicationCall) {
    call.respondProblem(
        status = HttpStatusCode.BadRequest,
        code = INVALID_IF_MATCH_CODE,
        detail = INVALID_IF_MATCH_DETAIL,
    )
}

internal suspend fun respondVehicleError(
    call: ApplicationCall,
    error: VehicleError,
) {
    if (error == VehicleError.VIRUS_SCANNER_UNAVAILABLE || error == VehicleError.MEDIA_STORAGE_UNAVAILABLE) {
        call.response.headers.append(HttpHeaders.RetryAfter, "5")
    }
    call.respondProblem(status = error.toHttpStatusCode(), code = error.name)
}

internal fun VehicleError.toHttpStatusCode(): HttpStatusCode =
    when (this) {
        VehicleError.NOT_A_MEMBER -> HttpStatusCode.Forbidden
        VehicleError.NOT_ADMIN -> HttpStatusCode.Forbidden
        VehicleError.VEHICLE_NOT_FOUND -> HttpStatusCode.NotFound
        VehicleError.INVALID_LICENSE_PLATE -> HttpStatusCode.BadRequest
        VehicleError.LICENSE_PLATE_TAKEN -> HttpStatusCode.Conflict
        VehicleError.INVALID_IMAGE -> HttpStatusCode.BadRequest
        VehicleError.VIRUS_SCANNER_UNAVAILABLE -> HttpStatusCode.ServiceUnavailable
        VehicleError.MEDIA_STORAGE_UNAVAILABLE -> HttpStatusCode.ServiceUnavailable
        VehicleError.PRECONDITION_FAILED -> HttpStatusCode.PreconditionFailed
    }
