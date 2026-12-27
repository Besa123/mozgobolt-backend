/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.domain.audit

import java.time.Instant

/** Security-relevant event types recorded in the append-only audit log. */
enum class SecurityAuditEventType {
    /** Successful user authentication. */
    LOGIN_SUCCEEDED,

    /** Failed authentication attempt. */
    LOGIN_FAILED,

    /** Refresh token rotation succeeded. */
    TOKEN_REFRESHED,

    /** Reused refresh token triggered family revocation. */
    TOKEN_REFRESH_REUSE_DETECTED,

    /** Explicit user or device logout. */
    LOGOUT,

    /** Explicit revocation of a specific refresh session by the user or system. */
    SESSION_REVOKED,

    /** TOTP multi-factor enrollment started and pending secret stored. */
    MFA_SETUP_STARTED,

    /** TOTP multi-factor authentication confirmed and enabled for the account. */
    MFA_ENABLED,

    /** TOTP multi-factor authentication disabled for the account. */
    MFA_DISABLED,

    /** Multi-factor verification failed during challenge or enrollment confirmation. */
    MFA_VERIFICATION_FAILED,

    /** Single-use MFA recovery code consumed to complete authentication. */
    MFA_RECOVERY_CODE_USED,

    /** Password reset requested. */
    PASSWORD_RESET_REQUESTED,

    /** Password reset completed. */
    PASSWORD_RESET_COMPLETED,

    /** Email verification completed. */
    EMAIL_VERIFICATION_COMPLETED,

    /** User account permanently deleted. */
    ACCOUNT_DELETED,

    /** User or company role modified. */
    ROLE_CHANGED,

    /** Permission grant modified. */
    PERMISSION_CHANGED,

    /** Privileged administrative action performed. */
    ADMIN_ACTION,

    /** Security-relevant runtime configuration changed. */
    CONFIG_CHANGED,
}

/** Terminal outcome for a security-relevant event. */
enum class SecurityAuditOutcome {
    /** Action completed successfully. */
    SUCCEEDED,

    /** Action denied by authorization or policy. */
    DENIED,

    /** Action failed due to error or invalid credentials. */
    FAILED,
}

/**
 * Redacted, append-only security audit record.
 *
 * Never place raw passwords, tokens, emails, request bodies, device IDs, or coordinates here.
 * [changedFields] contains only field *names* (never values).
 */
data class SecurityAuditEntry(
    /** UTC instant when the event occurred. */
    val occurredAt: Instant,
    /** Category of security event recorded. */
    val eventType: SecurityAuditEventType,
    /** Terminal outcome of the action. */
    val outcome: SecurityAuditOutcome,
    /** Authenticated actor user ID, if known (stored without a foreign key). */
    val actorUserId: Long? = null,
    /** Actor role name at event time, if known. */
    val actorRole: String? = null,
    /** Opaque/hashed session or token-family reference (never a raw token). */
    val sessionId: String? = null,
    /** Sanitized request/correlation identifier. */
    val requestId: String? = null,
    /** Target resource category (for example, `USER` or `COMPANY`). */
    val targetType: String? = null,
    /** Target resource identifier as text. */
    val targetId: String? = null,
    /** Redacted list of changed field names only (never values). */
    val changedFields: List<String> = emptyList(),
    /** Optional machine-readable reason code. */
    val reasonCode: String? = null,
    /** Optional keyed hash of source IP (never a raw IP). */
    val sourceIpHash: String? = null,
)

/** Port for writing append-only security audit rows inside the caller's database transaction. */
interface SecurityAuditLog {
    /** Appends [entry] atomically within the currently active database transaction. */
    fun appendInCurrentTransaction(entry: SecurityAuditEntry)
}
