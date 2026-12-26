/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.moderation.routing

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.idempotency.idempotent
import com.mozgobolt.core.data.idempotency.idempotentResult
import com.mozgobolt.core.modules.plugin.AUTH_LIMIT
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.routing.dto.response.idempotentProblem
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.optionalAuthRateLimitedApi
import com.mozgobolt.feature.moderation.domain.ModerationService
import com.mozgobolt.feature.moderation.domain.model.ModerationTargetType
import com.mozgobolt.feature.moderation.domain.model.ModerationTrack
import com.mozgobolt.feature.moderation.domain.model.SubmitContentReportCommand
import com.mozgobolt.feature.moderation.routing.dto.request.SubmitContentReportRequestDto
import com.mozgobolt.feature.moderation.routing.dto.response.toResponseDto
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import kotlinx.serialization.json.Json

private const val MODERATION_REPORTS_PATH = "/moderation/reports"

fun Route.moderationRoutes(
    moderationService: ModerationService,
    idempotencyStore: IdempotencyStore,
) {
    optionalAuthRateLimitedApi(limitName = AUTH_LIMIT) {
        validatedPost<SubmitContentReportRequestDto>(
            path = MODERATION_REPORTS_PATH,
            limit = BodyLimit.TINY,
            timeout = RequestTimeout.STANDARD,
        ) { request ->
            val submittedByUserId = call.currentUserIdOrNull()
            idempotent(
                idempotencyStore,
                requestFingerprint = "${submittedByUserId ?: "anon"}:${Json.encodeToString(request)}",
            ) {
                moderationService
                    .submitReport(
                        SubmitContentReportCommand(
                            track = ModerationTrack.valueOf(request.track),
                            targetType = ModerationTargetType.valueOf(request.targetType),
                            targetId = request.targetId,
                            reason = request.reason,
                            exactLocation = request.exactLocation,
                            reporterName = request.reporterName,
                            reporterEmail = request.reporterEmail,
                            isGoodFaithConfirmed = request.isGoodFaithConfirmed,
                            isCsamReport = request.isCsamReport,
                            submittedByUserId = submittedByUserId,
                        ),
                    )
                    .fold(
                        onSuccess = { report ->
                            idempotentResult(
                                statusCode = HttpStatusCode.Created,
                                body = report.toResponseDto(),
                            )
                        },
                        onError = { error ->
                            idempotentProblem(
                                statusCode = HttpStatusCode.BadRequest,
                                code = error.name,
                            )
                        },
                    )
            }
        }
    }
}
