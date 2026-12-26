/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.routing

import com.mozgobolt.core.data.idempotency.IdempotencyStore
import com.mozgobolt.core.data.idempotency.idempotent
import com.mozgobolt.core.data.idempotency.idempotentResult
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.core.modules.acceptedLanguages
import com.mozgobolt.core.modules.plugin.API_LIMIT
import com.mozgobolt.core.modules.plugin.BodyLimit
import com.mozgobolt.core.modules.plugin.RequestTimeout
import com.mozgobolt.core.modules.plugin.limitedDelete
import com.mozgobolt.core.modules.plugin.validatedPost
import com.mozgobolt.core.routing.dto.response.idempotentProblem
import com.mozgobolt.core.routing.dto.response.respondProblem
import com.mozgobolt.core.utility.functions.currentUserIdOrNull
import com.mozgobolt.core.utility.functions.protectedApi
import com.mozgobolt.core.utility.functions.publicRateLimitedApi
import com.mozgobolt.core.utility.functions.requirePositiveLongParam
import com.mozgobolt.core.utility.functions.respondUnauthorized
import com.mozgobolt.feature.compliance.domain.ComplianceService
import com.mozgobolt.feature.compliance.domain.model.AcknowledgeTrackingNoticeCommand
import com.mozgobolt.feature.compliance.domain.model.ComplianceConstraints
import com.mozgobolt.feature.compliance.domain.model.ComplianceError
import com.mozgobolt.feature.compliance.domain.model.ConsentPurpose
import com.mozgobolt.feature.compliance.domain.model.LegalDocumentVersion
import com.mozgobolt.feature.compliance.domain.model.RecordConsentCommand
import com.mozgobolt.feature.compliance.routing.dto.request.AcknowledgeTrackingNoticeRequestDto
import com.mozgobolt.feature.compliance.routing.dto.request.RecordConsentRequestDto
import com.mozgobolt.feature.compliance.routing.dto.response.AlgorithmicTransparencyDto
import com.mozgobolt.feature.compliance.routing.dto.response.ComplaintHandlingSummaryDto
import com.mozgobolt.feature.compliance.routing.dto.response.HumanReviewSummaryDto
import com.mozgobolt.feature.compliance.routing.dto.response.ImpresszumResponseDto
import com.mozgobolt.feature.compliance.routing.dto.response.MachineReadableTermsResponseDto
import com.mozgobolt.feature.compliance.routing.dto.response.ModerationPolicySummaryDto
import com.mozgobolt.feature.compliance.routing.dto.response.toResponseDto
import com.mozgobolt.feature.compliance.routing.dto.response.toSummaryDto
import com.mozgobolt.feature.user.routing.anyAuthenticatedRole
import com.mozgobolt.feature.user.routing.requireVerifiedEmail
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.Locale

private const val INVALID_LANGUAGE_CODE = "INVALID_LANGUAGE"
private const val INVALID_COMPANY_ID = "INVALID_COMPANY_ID"
private const val TERMS_SCHEMA_VERSION = "1.0"
private const val COMPLAINT_RESPONSE_SLA_DAYS = 30
private const val COMPLAINT_RETENTION_YEARS = 3
private const val UI_SURFACE_HEADER = "X-Ui-Surface"
private const val DEFAULT_WITHDRAWAL_SURFACE = "api"
private val LANGUAGE_PATTERN = Regex("^[a-zA-Z]{2,8}(?:-[a-zA-Z0-9]{2,8})?\\z")

fun Route.complianceRoutes(
    complianceService: ComplianceService,
    legalConfig: AppConfig.Legal,
    idempotencyStore: IdempotencyStore,
    isUserEmailVerified: suspend (Long) -> Boolean = { true },
) {
    publicRateLimitedApi(limitName = API_LIMIT) {
        registerPublicLegalRoutes(complianceService = complianceService, legalConfig = legalConfig)
    }

    // Unverified accounts are explicitly permitted to view, grant, and withdraw GDPR consents.
    protectedApi {
        anyAuthenticatedRole {
            registerConsentRoutes(complianceService = complianceService, idempotencyStore = idempotencyStore)
            requireVerifiedEmail(
                isUserEmailVerified = isUserEmailVerified,
                message = "Verify your email address before managing workplace tracking notices",
            ) {
                registerTrackingNoticeRoutes(
                    complianceService = complianceService,
                    idempotencyStore = idempotencyStore,
                )
            }
        }
    }
}

private fun Route.registerPublicLegalRoutes(
    complianceService: ComplianceService,
    legalConfig: AppConfig.Legal,
) {
    get("/legal/impresszum") {
        call.respond(HttpStatusCode.OK, legalConfig.toImpresszumDto())
    }

    get("/legal/terms") {
        val languageFilter = parseOptionalLanguageQueryOrRespond(call) ?: return@get
        val documents = complianceService.listCurrentDocuments(languageFilter.value)
        call.respond(
            HttpStatusCode.OK,
            buildMachineReadableTerms(legalConfig = legalConfig, documents = documents),
        )
    }

    get("/legal/documents/current") {
        val languageFilter = parseOptionalLanguageQueryOrRespond(call) ?: return@get
        val documents = complianceService.listCurrentDocuments(languageFilter.value)
        call.respond(HttpStatusCode.OK, documents.map { document -> document.toResponseDto() })
    }
}

private fun Route.registerConsentRoutes(
    complianceService: ComplianceService,
    idempotencyStore: IdempotencyStore,
) {
    get("/consents") {
        val userId = call.currentUserIdOrNull() ?: return@get call.respondUnauthorized()
        val states = complianceService.listUserConsents(userId)
        call.respond(HttpStatusCode.OK, states.map { state -> state.toResponseDto() })
    }

    validatedPost<RecordConsentRequestDto>(
        "/consents",
        BodyLimit.TINY,
        RequestTimeout.STANDARD,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()
        val purpose = ConsentPurpose.valueOf(request.purpose)
        val expiresAt = request.expiresAt?.let(Instant::parse)

        idempotent(
            idempotencyStore,
            requestFingerprint = "$userId:${Json.encodeToString(request)}",
        ) {
            val recordResult =
                complianceService.recordConsent(
                    RecordConsentCommand(
                        userId = userId,
                        purpose = purpose,
                        legalDocumentVersionId = request.legalDocumentVersionId,
                        uiSurface = request.uiSurface,
                        method = request.method,
                        expiresAt = expiresAt,
                    ),
                )
            recordResult.fold(
                onSuccess = { record ->
                    idempotentResult(
                        statusCode = HttpStatusCode.Created,
                        body = record.toResponseDto(),
                    )
                },
                onError = { error ->
                    idempotentProblem(statusCode = error.toHttpStatusCode(), code = error.name)
                },
            )
        }
    }

    limitedDelete("/consents/{purposeCode}", limit = BodyLimit.TINY, timeout = RequestTimeout.FAST) {
        val userId = call.currentUserIdOrNull() ?: return@limitedDelete call.respondUnauthorized()
        val rawPurpose = call.parameters["purposeCode"]?.trim().orEmpty()
        val purpose = ConsentPurpose.entries.firstOrNull { it.name == rawPurpose }
        if (purpose == null) {
            return@limitedDelete call.respondProblem(
                status = HttpStatusCode.BadRequest,
                code = ComplianceError.INVALID_PURPOSE.name,
            )
        }
        val uiSurface = call.parseUiSurfaceHeader()
        complianceService.withdrawConsent(userId = userId, purpose = purpose, uiSurface = uiSurface).fold(
            onSuccess = { record -> call.respond(HttpStatusCode.OK, record.toResponseDto()) },
            onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
        )
    }
}

private fun Route.registerTrackingNoticeRoutes(
    complianceService: ComplianceService,
    idempotencyStore: IdempotencyStore,
) {
    get("/companies/{companyId}/tracking-notice") {
        val userId = call.currentUserIdOrNull() ?: return@get call.respondUnauthorized()
        val companyId = call.requirePositiveLongParam("companyId", INVALID_COMPANY_ID) ?: return@get
        val languageFilter = parseOptionalLanguageQueryOrRespond(call) ?: return@get

        complianceService
            .getTrackingNoticeStatus(
                userId = userId,
                companyId = companyId,
                language = languageFilter.value,
            )
            .fold(
                onSuccess = { status -> call.respond(HttpStatusCode.OK, status.toResponseDto()) },
                onError = { error -> call.respondProblem(status = error.toHttpStatusCode(), code = error.name) },
            )
    }

    validatedPost<AcknowledgeTrackingNoticeRequestDto>(
        "/companies/{companyId}/tracking-notice/acknowledge",
        BodyLimit.TINY,
        RequestTimeout.STANDARD,
    ) { request ->
        val userId = call.currentUserIdOrNull() ?: return@validatedPost call.respondUnauthorized()
        val companyId = call.requirePositiveLongParam("companyId", INVALID_COMPANY_ID) ?: return@validatedPost

        idempotent(
            idempotencyStore,
            requestFingerprint = "$userId:$companyId:${Json.encodeToString(request)}",
        ) {
            val ackResult =
                complianceService.acknowledgeTrackingNotice(
                    AcknowledgeTrackingNoticeCommand(
                        userId = userId,
                        companyId = companyId,
                        legalDocumentVersionId = request.legalDocumentVersionId,
                        actorCapacity = request.actorCapacity,
                    ),
                )
            ackResult.fold(
                onSuccess = { ack ->
                    idempotentResult(
                        statusCode = HttpStatusCode.OK,
                        body = ack.toResponseDto(),
                    )
                },
                onError = { error ->
                    idempotentProblem(statusCode = error.toHttpStatusCode(), code = error.name)
                },
            )
        }
    }
}

private data class OptionalLanguageFilter(
    val value: String?,
)

private suspend fun parseOptionalLanguageQueryOrRespond(call: ApplicationCall): OptionalLanguageFilter? {
    val rawValues = call.request.queryParameters.getAll("language") ?: return OptionalLanguageFilter(null)
    val single = rawValues.singleOrNull()?.trim()
    val isValid =
        single != null &&
            single.length <= ComplianceConstraints.LANGUAGE_MAX_LENGTH &&
            LANGUAGE_PATTERN.matches(single)
    return if (isValid) {
        OptionalLanguageFilter(single.lowercase(Locale.ROOT))
    } else {
        call.respondProblem(
            status = HttpStatusCode.BadRequest,
            code = INVALID_LANGUAGE_CODE,
            detail = "language must be a single BCP-47 language tag (e.g. hu, en)",
        )
        null
    }
}

private fun ApplicationCall.parseUiSurfaceHeader(): String {
    val headerValue = request.header(UI_SURFACE_HEADER) ?: return DEFAULT_WITHDRAWAL_SURFACE
    val trimmed = headerValue.trim()
    val isValid =
        trimmed.isNotEmpty() &&
            trimmed.length <= ComplianceConstraints.UI_SURFACE_MAX_LENGTH &&
            trimmed.none(Char::isISOControl)
    return if (isValid) trimmed else DEFAULT_WITHDRAWAL_SURFACE
}

private fun AppConfig.Legal.toImpresszumDto(): ImpresszumResponseDto =
    ImpresszumResponseDto(
        providerName = providerName,
        seatAddress = seatAddress,
        contactEmail = contactEmail,
        registrationCourt = registrationCourt,
        registrationNumber = registrationNumber,
        taxNumber = taxNumber,
        hostingProviderName = hostingProviderName,
        hostingProviderAddress = hostingProviderAddress,
        hostingProviderEmail = hostingProviderEmail,
        dsaAuthorityContactEmail = dsaAuthorityContactEmail,
        dsaUserContactEmail = dsaUserContactEmail,
        dsaUserContactUrl = dsaUserContactUrl,
        dsaAcceptedLanguages = acceptedLanguages(),
        isNonAutomatedUserContact = true,
    )

private fun buildMachineReadableTerms(
    legalConfig: AppConfig.Legal,
    documents: List<LegalDocumentVersion>,
): MachineReadableTermsResponseDto =
    MachineReadableTermsResponseDto(
        schemaVersion = TERMS_SCHEMA_VERSION,
        serviceName = legalConfig.providerName,
        acceptedLanguages = legalConfig.acceptedLanguages(),
        moderationPolicies =
            ModerationPolicySummaryDto(
                prohibitedContentCategories =
                    listOf(
                        "illegal_content",
                        "intellectual_property_infringement",
                        "minor_personality_rights_violation",
                        "impersonation_or_fraud",
                        "spam_or_abusive_conduct",
                    ),
                restrictionMeasures =
                    listOf(
                        "visibility_restriction",
                        "content_removal",
                        "account_suspension",
                        "account_termination",
                    ),
                isNoticeAndActionSupported = true,
                isStatementOfReasonsProvided = true,
            ),
        algorithmicTransparency =
            AlgorithmicTransparencyDto(
                hasAutomatedModeration = false,
                hasAlgorithmicAdProfiling = false,
                recommenderParameters =
                    listOf(
                        "geographic_proximity",
                        "active_shift_status",
                        "user_favorites",
                    ),
                isNonProfilingModeAvailable = true,
            ),
        humanReview =
            HumanReviewSummaryDto(
                isHumanReviewAvailable = true,
                humanReviewTrigger = "all_moderation_decisions_and_internal_complaints",
                contactEmail = legalConfig.dsaUserContactEmail,
                contactUrl = legalConfig.dsaUserContactUrl,
            ),
        internalComplaintHandling =
            ComplaintHandlingSummaryDto(
                isAvailable = true,
                responseSlaDays = COMPLAINT_RESPONSE_SLA_DAYS,
                retentionYears = COMPLAINT_RETENTION_YEARS,
                complaintEmail = legalConfig.dsaUserContactEmail,
                complaintUrl = legalConfig.dsaUserContactUrl,
            ),
        currentDocuments = documents.map { document -> document.toSummaryDto() },
    )

private fun ComplianceError.toHttpStatusCode(): HttpStatusCode =
    when (this) {
        ComplianceError.DOCUMENT_VERSION_NOT_FOUND -> HttpStatusCode.NotFound
        ComplianceError.INVALID_PURPOSE -> HttpStatusCode.BadRequest
        ComplianceError.INVALID_CONSENT_REQUEST -> HttpStatusCode.BadRequest
        ComplianceError.NOT_A_MEMBER -> HttpStatusCode.Forbidden
        ComplianceError.INVALID_DOCUMENT_TYPE -> HttpStatusCode.BadRequest
        ComplianceError.INVALID_ACTOR_CAPACITY -> HttpStatusCode.BadRequest
    }
