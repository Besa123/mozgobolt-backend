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
import com.mozgobolt.feature.vehicle.domain.VehicleService
import com.mozgobolt.feature.vehicle.domain.model.VehicleError
import com.mozgobolt.feature.vehicle.domain.model.VehiclePictureResult
import com.mozgobolt.feature.vehicle.routing.dto.response.VehicleResponseDto
import com.mozgobolt.feature.vehicle.routing.dto.response.toResponseDto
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
private const val CORP_HEADER = "Cross-Origin-Resource-Policy"
private const val CORP_CROSS_ORIGIN = "cross-origin"
private const val PARAM_COMPANY_ID = "companyId"
private val UPLOAD_BYTE_BUDGET =
    WeightedRateLimitPolicy(
        bucket = UPLOAD_BYTES_LIMIT,
        limit = UPLOAD_KIB_MAX_PER_WINDOW,
        window = UPLOAD_KIB_WINDOW,
    )

@Suppress("ReturnCount")
internal suspend fun RoutingContext.preCheckUploadVehiclePicture(vehicleService: VehicleService): Boolean {
    val userId =
        call.currentUserIdOrNull() ?: run {
            call.respondUnauthorized()
            return false
        }
    val companyId = call.requirePositiveLongParam(PARAM_COMPANY_ID, INVALID_COMPANY_ID) ?: return false
    val vehicleId = call.requirePositiveLongParam("id", INVALID_VEHICLE_ID) ?: return false
    val expectedVersion =
        when (val parsed = parseIfMatchVersion(call.request.headers.getAll(HttpHeaders.IfMatch))) {
            IfMatchParseResult.Missing -> {
                null
            }

            is IfMatchParseResult.Matched -> {
                parsed.expectedVersion
            }

            IfMatchParseResult.Invalid -> {
                call.respondInvalidIfMatch()
                return false
            }
        }
    val precheckError =
        vehicleService.canUploadPicture(
            adminUserId = userId,
            companyId = companyId,
            vehicleId = vehicleId,
            expectedVersion = expectedVersion,
        )
    if (precheckError != null) {
        call.respondVehicleError(precheckError)
        return false
    }
    val contentLength = call.request.contentLength()
    val probeKib =
        if (contentLength != null && contentLength > 0L) {
            bytesToRateLimitKib(contentLength)
        } else {
            1
        }
    return consumeWeightedRateLimit(call = call, policy = UPLOAD_BYTE_BUDGET, weight = probeKib)
}

@Suppress("ReturnCount")
internal suspend fun RoutingContext.handleUploadVehiclePicture(
    vehicleService: VehicleService,
    file: Path,
) {
    val userId = call.currentUserIdOrNull() ?: return call.respondUnauthorized()
    val companyId = call.requirePositiveLongParam(PARAM_COMPANY_ID, INVALID_COMPANY_ID) ?: return
    val vehicleId = call.requirePositiveLongParam("id", INVALID_VEHICLE_ID) ?: return
    val expectedVersion =
        when (val parsed = parseIfMatchVersion(call.request.headers.getAll(HttpHeaders.IfMatch))) {
            IfMatchParseResult.Missing -> null
            is IfMatchParseResult.Matched -> parsed.expectedVersion
            IfMatchParseResult.Invalid -> return call.respondInvalidIfMatch()
        }
    val actualKib = bytesToRateLimitKib(readFileSizeBytes(file))
    val declaredLength = call.request.contentLength()
    val preChargedKib =
        if (declaredLength != null && declaredLength > 0L) {
            bytesToRateLimitKib(declaredLength)
        } else {
            1
        }
    val remainingKib = actualKib - preChargedKib
    if (
        remainingKib > 0 &&
        !consumeWeightedRateLimit(call = call, policy = UPLOAD_BYTE_BUDGET, weight = remainingKib)
    ) {
        return
    }

    val uploadResult =
        vehicleService.uploadVehiclePicture(
            adminUserId = userId,
            companyId = companyId,
            vehicleId = vehicleId,
            file = file,
            expectedVersion = expectedVersion,
        )
    uploadResult.fold(
        onSuccess = { vehicle ->
            call.setVersionEtag(vehicle.version)
            call.respond<VehicleResponseDto>(HttpStatusCode.OK, vehicle.toResponseDto())
        },
        onError = { error -> call.respondVehicleError(error) },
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
                            .withParameter(ContentDisposition.Parameters.FileName, "vehicle-$vehicleId.jpg")
                            .toString(),
                    )
                    call.respondBytes(result.picture.bytes, ContentType.Image.JPEG)
                }
            }
        },
        onError = { error -> call.respondVehicleError(error) },
    )
}

@Suppress("SuspendFunWithCoroutineScopeReceiver")
private suspend fun ApplicationCall.respondInvalidIfMatch() {
    respondProblem(
        status = HttpStatusCode.BadRequest,
        code = INVALID_IF_MATCH_CODE,
        detail = INVALID_IF_MATCH_DETAIL,
    )
}

@Suppress("SuspendFunWithCoroutineScopeReceiver")
internal suspend fun ApplicationCall.respondVehicleError(error: VehicleError) {
    if (error == VehicleError.VIRUS_SCANNER_UNAVAILABLE || error == VehicleError.MEDIA_STORAGE_UNAVAILABLE) {
        response.headers.append(HttpHeaders.RetryAfter, "5")
    }
    respondProblem(status = error.toHttpStatusCode(), code = error.name)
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
