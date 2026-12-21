/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.audit.database

import com.mozgobolt.core.database.timestamptz
import com.mozgobolt.core.domain.audit.SecurityAuditEventType
import com.mozgobolt.core.domain.audit.SecurityAuditOutcome
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.core.inList

private const val EVENT_TYPE_MAX_LENGTH = 64
private const val OUTCOME_MAX_LENGTH = 16
private const val ACTOR_ROLE_MAX_LENGTH = 32
private const val SESSION_ID_MAX_LENGTH = 128
private const val REQUEST_ID_MAX_LENGTH = 128
private const val TARGET_TYPE_MAX_LENGTH = 64
private const val TARGET_ID_MAX_LENGTH = 128
private const val REASON_CODE_MAX_LENGTH = 64
private const val SOURCE_IP_HASH_MAX_LENGTH = 64

/**
 * Append-only security audit trail.
 *
 * Intentionally carries ZERO foreign keys so user/company deletion neither cascades away nor is
 * blocked by historical audit evidence. Immutability is enforced in PostgreSQL by a BEFORE
 * UPDATE OR DELETE trigger in `V1__init_schema.sql`.
 */
object SecurityAuditLogTable : LongIdTable("security_audit_log") {
    val actorUserId = long("actor_user_id").nullable()
    val occurredAt = timestamptz("occurred_at")
    val eventType = enumerationByName<SecurityAuditEventType>("event_type", EVENT_TYPE_MAX_LENGTH)
    val outcome = enumerationByName<SecurityAuditOutcome>("outcome", OUTCOME_MAX_LENGTH)
    val actorRole = varchar("actor_role", ACTOR_ROLE_MAX_LENGTH).nullable()
    val sessionId = varchar("session_id", SESSION_ID_MAX_LENGTH).nullable()
    val requestId = varchar("request_id", REQUEST_ID_MAX_LENGTH).nullable()
    val targetType = varchar("target_type", TARGET_TYPE_MAX_LENGTH).nullable()
    val targetId = varchar("target_id", TARGET_ID_MAX_LENGTH).nullable()
    val changedFields = text("changed_fields").nullable()
    val reasonCode = varchar("reason_code", REASON_CODE_MAX_LENGTH).nullable()
    val sourceIpHash = varchar("source_ip_hash", SOURCE_IP_HASH_MAX_LENGTH).nullable()

    init {
        index("security_audit_log_occurred_at_id_idx", false, occurredAt, id)
        index("security_audit_log_actor_user_id_occurred_at_idx", false, actorUserId, occurredAt)
        index("security_audit_log_event_type_occurred_at_idx", false, eventType, occurredAt)
        check("security_audit_log_event_type_check") {
            eventType inList SecurityAuditEventType.entries
        }
        check("security_audit_log_outcome_check") {
            outcome inList SecurityAuditOutcome.entries
        }
    }
}
