/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.feature.compliance.service

import com.mozgobolt.core.database.TransactionalRunner
import com.mozgobolt.core.database.setSystemRlsScopeInCurrentTransaction
import com.mozgobolt.core.domain.AppResult
import com.mozgobolt.core.modules.AppConfig
import com.mozgobolt.feature.compliance.domain.PrivacyExportRepository
import com.mozgobolt.feature.compliance.domain.PrivacyRightsService
import com.mozgobolt.feature.compliance.domain.model.ComplianceConstraints
import com.mozgobolt.feature.compliance.domain.model.ConsentAction
import com.mozgobolt.feature.compliance.domain.model.ExportMetadata
import com.mozgobolt.feature.compliance.domain.model.ExportRetentionWindows
import com.mozgobolt.feature.compliance.domain.model.PersonalDataExport
import com.mozgobolt.feature.compliance.domain.model.PersonalDataExportSnapshot
import com.mozgobolt.feature.compliance.domain.model.PrivacyExportMetadataConfig
import com.mozgobolt.feature.compliance.domain.model.PrivacyExportScope
import com.mozgobolt.feature.compliance.domain.model.PrivacyRightsError
import com.mozgobolt.feature.sync.domain.SyncService
import com.mozgobolt.feature.sync.domain.model.SyncEntityType
import com.mozgobolt.feature.sync.domain.model.SyncOperation
import com.mozgobolt.feature.user.domain.UserPrivacyRestrictionRepository
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionState
import com.mozgobolt.feature.user.domain.model.ProcessingRestrictionStatus
import com.mozgobolt.feature.user.domain.model.UserRole
import com.mozgobolt.feature.vehicleAssignment.domain.VehicleAssignmentQueryRepository
import com.mozgobolt.feature.vehicleAssignment.domain.model.DriverActorCapacity
import com.mozgobolt.feature.vehicleTracking.domain.VehicleLocationHub
import java.time.Clock
import java.time.Instant

private const val DATA_PROTECTION_SUPERVISOR =
    "NAIH (Nemzeti Adatvédelmi és Információszabadság Hatóság)"

private val LEGAL_BASIS_SUMMARY =
    listOf(
        "GDPR Art. 6(1)(b) contract performance: account authentication, company fleet shifts, and live map delivery",
        "GDPR Art. 6(1)(a) consent: proximity alerts, optional analytics, and public driver contact sharing",
        "GDPR Art. 6(1)(c) legal obligation: statutory audit records, tax/legal compliance, and legal holds",
        "GDPR Art. 6(1)(f) legitimate interest: security monitoring, rate limiting, and fraud/spoofing prevention",
    )

private val RIGHTS_SUMMARY =
    listOf(
        "GDPR Art. 15: Right of access to personal data and processing metadata",
        "GDPR Art. 16: Right to rectification of inaccurate profile and contact data",
        "GDPR Art. 17: Right to erasure (self-service account deletion and shift history deletion)",
        "GDPR Art. 18: Right to restriction of processing",
        "GDPR Art. 20: Right to data portability in structured machine-readable JSON",
        "GDPR Art. 21 & Art. 7(3): Right to object and right to withdraw consent at any time",
        "GDPR Art. 77: Right to lodge a complaint with NAIH",
    )

class PrivacyRightsServiceI(
    private val privacyExportRepository: PrivacyExportRepository,
    private val userPrivacyRestrictionRepository: UserPrivacyRestrictionRepository,
    private val tx: TransactionalRunner,
    private val clock: Clock = Clock.systemUTC(),
    private val metadataConfig: PrivacyExportMetadataConfig = PrivacyExportMetadataConfig(),
    private val vehicleAssignmentQueryRepository: VehicleAssignmentQueryRepository? = null,
    private val vehicleLocationHub: VehicleLocationHub? = null,
    private val syncService: SyncService? = null,
) : PrivacyRightsService {
    private sealed interface ReasonValidationResult {
        data class Valid(
            val value: String?,
        ) : ReasonValidationResult

        data object TooLong : ReasonValidationResult
    }

    override suspend fun exportPersonalData(
        userId: Long,
        scope: PrivacyExportScope,
    ): AppResult<PersonalDataExport, PrivacyRightsError> {
        val exportedAt = clock.instant()
        val snapshot =
            tx.transactional {
                privacyExportRepository.findUserPersonalData(userId)
            } ?: return AppResult.Error(PrivacyRightsError.USER_NOT_FOUND)
        return AppResult.Success(buildExport(snapshot, scope, exportedAt))
    }

    override suspend fun requestRestriction(
        userId: Long,
        state: ProcessingRestrictionState,
        reason: String?,
    ): AppResult<ProcessingRestrictionStatus, PrivacyRightsError> {
        if (state == ProcessingRestrictionState.NONE) {
            return AppResult.Error(PrivacyRightsError.INVALID_RESTRICTION_STATE)
        }
        val normalizedReason =
            when (val reasonValidation = validateRestrictionReason(reason)) {
                ReasonValidationResult.TooLong -> {
                    return AppResult.Error(PrivacyRightsError.INVALID_RESTRICTION_REASON)
                }

                is ReasonValidationResult.Valid -> {
                    reasonValidation.value
                }
            }
        val restrictedAt = clock.instant()
        val (result, activeAssignment) =
            tx.transactional {
                setSystemRlsScopeInCurrentTransaction()
                val wasUpdated =
                    userPrivacyRestrictionRepository.updateProcessingRestriction(
                        userId = userId,
                        state = state,
                        reason = normalizedReason,
                        restrictedAt = restrictedAt,
                    )
                if (!wasUpdated) {
                    return@transactional AppResult.Error(PrivacyRightsError.USER_NOT_FOUND) to null
                }
                syncService?.recordChange(
                    userId = userId,
                    entityType = SyncEntityType.USER_PROFILE,
                    entityId = userId,
                    operation = SyncOperation.UPSERT,
                )
                val active = vehicleAssignmentQueryRepository?.findActiveForVendor(userId)
                AppResult.Success(
                    ProcessingRestrictionStatus(
                        state = state,
                        reason = normalizedReason,
                        restrictedAt = restrictedAt,
                    ),
                ) to active
            }
        if (result is AppResult.Success) {
            activeAssignment?.let { vehicleLocationHub?.markOffline(it.vehicleId, it.id) }
        }
        return result
    }

    override suspend fun liftRestriction(userId: Long): AppResult<ProcessingRestrictionStatus, PrivacyRightsError> {
        val (result, activeAssignment) =
            tx.transactional {
                setSystemRlsScopeInCurrentTransaction()
                val wasUpdated =
                    userPrivacyRestrictionRepository.updateProcessingRestriction(
                        userId = userId,
                        state = ProcessingRestrictionState.NONE,
                        reason = null,
                        restrictedAt = null,
                    )
                if (!wasUpdated) {
                    return@transactional AppResult.Error(PrivacyRightsError.USER_NOT_FOUND) to null
                }
                syncService?.recordChange(
                    userId = userId,
                    entityType = SyncEntityType.USER_PROFILE,
                    entityId = userId,
                    operation = SyncOperation.UPSERT,
                )
                val active = vehicleAssignmentQueryRepository?.findActiveForVendor(userId)
                AppResult.Success(
                    ProcessingRestrictionStatus(
                        state = ProcessingRestrictionState.NONE,
                        reason = null,
                        restrictedAt = null,
                    ),
                ) to active
            }
        val canResumeShift = activeAssignment != null && !activeAssignment.trackingPaused
        if (result is AppResult.Success && canResumeShift) {
            vehicleLocationHub?.resumeAssignment(activeAssignment.vehicleId, activeAssignment.id)
        }
        return result
    }

    private fun validateRestrictionReason(reason: String?): ReasonValidationResult {
        val trimmed =
            reason?.run { trim().takeIf { it.isNotEmpty() } }
                ?: return ReasonValidationResult.Valid(null)
        return if (trimmed.length > ComplianceConstraints.RESTRICTION_REASON_MAX_LENGTH) {
            ReasonValidationResult.TooLong
        } else {
            ReasonValidationResult.Valid(trimmed)
        }
    }

    private fun buildExport(
        snapshot: PersonalDataExportSnapshot,
        scope: PrivacyExportScope,
        exportedAt: Instant,
    ): PersonalDataExport =
        when (scope) {
            PrivacyExportScope.ACCESS -> {
                PersonalDataExport(
                    scope = scope,
                    exportedAt = exportedAt,
                    profile = snapshot.profile,
                    companyMemberships = snapshot.companyMemberships,
                    savedLocations = snapshot.savedLocations,
                    companyFavorites = snapshot.companyFavorites,
                    vehicleAssignments = snapshot.vehicleAssignments,
                    consents = snapshot.consents,
                    policyAcknowledgements = snapshot.policyAcknowledgements,
                    deviceInstallations = snapshot.deviceInstallations,
                    vehiclePings = snapshot.vehiclePings,
                    metadata = buildExportMetadata(exportedAt),
                )
            }

            PrivacyExportScope.PORTABILITY -> {
                PersonalDataExport(
                    scope = scope,
                    exportedAt = exportedAt,
                    profile = snapshot.profile,
                    companyMemberships = null,
                    savedLocations = snapshot.savedLocations,
                    companyFavorites = snapshot.companyFavorites,
                    vehicleAssignments = snapshot.vehicleAssignments,
                    consents = snapshot.consents,
                    policyAcknowledgements = null,
                    deviceInstallations = null,
                    vehiclePings = null,
                    metadata = null,
                )
            }
        }

    private fun buildExportMetadata(exportedAt: Instant): ExportMetadata =
        ExportMetadata(
            exportedAt = exportedAt,
            legalBasisSummary = LEGAL_BASIS_SUMMARY,
            retentionWindows = metadataConfig.retentionWindows,
            configuredProcessors = metadataConfig.configuredProcessors,
            rightsSummary = RIGHTS_SUMMARY,
            supervisoryAuthority = DATA_PROTECTION_SUPERVISOR,
            enumLegend = buildEnumLegend(),
        )
}

private fun buildEnumLegend(): Map<String, Map<String, String>> =
    mapOf(
        "UserRole" to
            mapOf(
                UserRole.BUYER.name to "Customer account browsing live vendors and saving proximity alerts.",
                UserRole.VENDOR.name to "Vendor/driver account managing companies, vehicles, shifts, and telemetry.",
            ),
        "ProcessingRestrictionState" to
            mapOf(
                ProcessingRestrictionState.NONE.name to "No GDPR Art. 18 processing restriction is active.",
                ProcessingRestrictionState.RESTRICTED_ACCURACY.name to
                    "Processing restricted while data accuracy is contested (Art. 18(1)(a)).",
                ProcessingRestrictionState.RESTRICTED_UNLAWFUL_ALT.name to
                    "Processing restricted as an alternative to erasure (Art. 18(1)(b)).",
                ProcessingRestrictionState.RESTRICTED_LEGAL_CLAIM.name to
                    "Processing restricted while retained for legal claims (Art. 18(1)(c)).",
                ProcessingRestrictionState.RESTRICTED_OBJECTION_PENDING.name to
                    "Processing restricted pending Art. 21(1) objection review (Art. 18(1)(d)).",
            ),
        "ConsentAction" to
            mapOf(
                ConsentAction.GRANTED.name to "Explicit opt-in consent granted by the user.",
                ConsentAction.WITHDRAWN.name to "Consent explicitly withdrawn by the user.",
                ConsentAction.EXPIRED.name to "Time-limited consent reached its expiration timestamp.",
            ),
        "DriverActorCapacity" to
            mapOf(
                DriverActorCapacity.EMPLOYEE.name to
                    "Driver operating as an employee under workplace GPS notice (Mt. § 11/A).",
                DriverActorCapacity.CONTRACTOR_SOLE_PROPRIETOR.name to
                    "Independent contractor or sole proprietor operating a vehicle.",
            ),
    )

internal fun AppConfig.toPrivacyExportMetadataConfig(): PrivacyExportMetadataConfig =
    PrivacyExportMetadataConfig(
        retentionWindows =
            ExportRetentionWindows(
                syncEventsRetentionDays = retention.syncEventsRetentionDays,
                proximityNotificationsRetentionDays = retention.proximityNotificationsRetentionDays,
                securityAuditLogRetentionDays = retention.securityAuditLogRetentionDays,
                vehicleLocationsRetentionHours = retention.vehicleLocationsRetentionHours,
                vehicleAccessAuditLogRetentionDays = retention.vehicleAccessAuditLogRetentionDays,
                deviceInstallationIdleDays = retention.deviceInstallationIdleDays,
            ),
        configuredProcessors =
            buildList {
                add("PostgreSQL (primary relational database)")
                if (objectStorage.enabled) add("Object Storage (S3-compatible media storage)")
                if (email.resendApiKey.isNotBlank()) add("Resend (transactional email delivery)")
                if (sentry.dsn.isNotBlank()) add("Sentry (error monitoring)")
                if (push.enabled) add("Firebase Cloud Messaging (push notifications)")
                if (pubNub.enabled) add("PubNub (real-time sync signaling)")
                if (redis.url.isNotBlank()) add("Valkey/Redis (rate limiting & ephemeral pub/sub relay)")
                if (clamAv.enabled) add("ClamAV (upload malware scanning)")
            },
    )
