/*
 * SPDX-License-Identifier: Apache-2.0
 */

package com.mozgobolt.core.data.audit

import com.mozgobolt.core.data.audit.database.SecurityAuditLogTable
import com.mozgobolt.core.domain.audit.SecurityAuditEntry
import com.mozgobolt.core.domain.audit.SecurityAuditLog
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.jdbc.insert

private const val ACTOR_ROLE_MAX_LENGTH = 32
private const val SESSION_ID_MAX_LENGTH = 128
private const val REQUEST_ID_MAX_LENGTH = 128
private const val TARGET_TYPE_MAX_LENGTH = 64
private const val TARGET_ID_MAX_LENGTH = 128
private const val REASON_CODE_MAX_LENGTH = 64
private const val SOURCE_IP_HASH_MAX_LENGTH = 64
private const val FIELD_NAME_MAX_LENGTH = 64
private const val MAX_CHANGED_FIELDS = 64

private val AuditJson = Json

/**
 * Exposed implementation of [SecurityAuditLog].
 *
 * Sanitizes optional string metadata (strips control characters, trims, bounds length) so
 * malformed observability metadata never violates DB CHECK constraints or aborts a business write.
 */
class ExposedSecurityAuditLog : SecurityAuditLog {
    override fun appendInCurrentTransaction(entry: SecurityAuditEntry) {
        val redactedFields =
            entry.changedFields
                .asSequence()
                .mapNotNull { name -> sanitizeToken(name, FIELD_NAME_MAX_LENGTH) }
                .distinct()
                .take(MAX_CHANGED_FIELDS)
                .toList()

        SecurityAuditLogTable.insert { row ->
            row[actorUserId] = entry.actorUserId
            row[occurredAt] = entry.occurredAt
            row[eventType] = entry.eventType
            row[outcome] = entry.outcome
            row[actorRole] = sanitizeToken(entry.actorRole, ACTOR_ROLE_MAX_LENGTH)
            row[sessionId] = sanitizeToken(entry.sessionId, SESSION_ID_MAX_LENGTH)
            row[requestId] = sanitizeToken(entry.requestId, REQUEST_ID_MAX_LENGTH)
            row[targetType] = sanitizeToken(entry.targetType, TARGET_TYPE_MAX_LENGTH)
            row[targetId] = sanitizeToken(entry.targetId, TARGET_ID_MAX_LENGTH)
            row[changedFields] =
                if (redactedFields.isEmpty()) null else AuditJson.encodeToString(redactedFields)
            row[reasonCode] = sanitizeToken(entry.reasonCode, REASON_CODE_MAX_LENGTH)
            row[sourceIpHash] = sanitizeToken(entry.sourceIpHash, SOURCE_IP_HASH_MAX_LENGTH)
        }
    }

    internal companion object {
        fun sanitizeToken(
            raw: String?,
            maxLength: Int,
        ): String? {
            if (raw == null) return null
            val cleaned =
                buildString(raw.length.coerceAtMost(maxLength)) {
                    for (ch in raw) {
                        if (!ch.isISOControl() && length < maxLength) {
                            append(ch)
                        }
                    }
                }.trim()
            return cleaned.takeIf { it.isNotEmpty() }
        }
    }
}
